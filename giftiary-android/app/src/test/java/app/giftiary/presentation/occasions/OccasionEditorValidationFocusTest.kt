package app.giftiary.presentation.occasions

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
import app.giftiary.domain.model.OccasionType
import app.giftiary.domain.usecase.OccasionInputError
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.hasError
import app.giftiary.testing.keyboardShown
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A failed occasion save moves focus to the first error in the form's order: title, day, month,
 * year. The month is a selector: it takes focus without the keyboard and without opening its menu.
 */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OccasionEditorValidationFocusTest {

    @get:Rule
    val compose = createComposeRule()

    private var state by mutableStateOf(OccasionEditorUiState(isNew = true, status = OccasionEditorStatus.EDITING))
    // What the use case answers to the next save, as the view model shows it.
    private var answer = emptySet<OccasionInputError>()

    private val actions = OccasionEditorActions(
        onBack = {},
        onTypeChange = {},
        onTitleChange = {},
        onDayChange = {},
        onMonthChange = {},
        onYearChange = {},
        onRepeatsYearlyChange = {},
        onSave = { state = state.copy(errors = answer, revealFirstError = true) },
        onDeleteRequested = {},
        onDeleteConfirmed = {},
        onDeleteDismissed = {},
        onErrorShown = {},
        onFirstErrorRevealed = { state = state.copy(revealFirstError = false) },
    )

    private fun string(res: Int) = RuntimeEnvironment.getApplication().getString(res)

    private fun show() {
        compose.setContent { GiftiaryTheme { OccasionEditorScreen(state = state, actions = actions) } }
    }

    private fun save(vararg errors: OccasionInputError) {
        answer = errors.toSet()
        compose.onNodeWithText(string(R.string.occasion_editor_save)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test
    fun `without day and month the day is focused first, with the keyboard`() {
        show()
        save(OccasionInputError.DAY_REQUIRED, OccasionInputError.MONTH_REQUIRED)

        compose.onNode(hasError(R.string.occasion_error_day_required)).assertIsFocused()
        compose.onNode(hasError(R.string.occasion_error_month_required)).assertIsNotFocused()
        assertTrue(keyboardShown())
    }

    @Test
    fun `with the day fixed the month selector is focused, without the keyboard or its menu`() {
        show()
        save(OccasionInputError.MONTH_REQUIRED)

        compose.onNode(hasError(R.string.occasion_error_month_required)).assertIsFocused().assertIsDisplayed()
        assertFalse(keyboardShown())
        compose.onNodeWithText("December").assertDoesNotExist()
    }

    @Test
    fun `from the day with the keyboard open, a missing month moves focus to the selector and hides the keyboard`() {
        show()
        save(OccasionInputError.DAY_REQUIRED)
        compose.onNode(hasError(R.string.occasion_error_day_required)).assertIsFocused()
        assertTrue(keyboardShown())

        save(OccasionInputError.MONTH_REQUIRED)

        compose.onNode(hasError(R.string.occasion_error_month_required)).assertIsFocused()
        assertFalse(keyboardShown())
    }

    @Test
    fun `a custom occasion without a title is focused at the title, before the date`() {
        state = state.copy(type = OccasionType.CUSTOM)
        show()
        save(OccasionInputError.TITLE_REQUIRED, OccasionInputError.DAY_REQUIRED)

        compose.onNode(hasError(R.string.occasion_error_title_required)).assertIsFocused()
    }

    @Test
    fun `a bad year, last in the form, is brought into view`() {
        RuntimeEnvironment.setFontScale(2f)
        show()
        save(OccasionInputError.INVALID_YEAR)

        compose.onNode(hasError(R.string.occasion_error_invalid_year)).assertIsFocused().assertIsDisplayed()
    }
}
