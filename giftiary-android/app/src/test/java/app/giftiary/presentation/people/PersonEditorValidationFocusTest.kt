package app.giftiary.presentation.people

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import app.giftiary.R
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.hasError
import app.giftiary.testing.keyboardShown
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

/** A failed save of a person moves focus to the name, the one field that can be wrong. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PersonEditorValidationFocusTest {

    @get:Rule
    val compose = createComposeRule()

    private var state by mutableStateOf(PersonEditorUiState(isNewPerson = true, status = EditorStatus.EDITING))
    private var saves = 0
    private var reveals = 0

    private fun show() {
        compose.setContent {
            GiftiaryTheme {
                PersonEditorScreen(
                    state = state,
                    onBack = {},
                    onNameChange = { state = state.copy(name = it, showNameRequired = false) },
                    onRelationshipChange = { state = state.copy(relationship = it) },
                    // As the view model: a blank name is refused and asks once for the error.
                    onSave = {
                        if (state.name.isBlank()) state = state.copy(showNameRequired = true, revealFirstError = true) else saves++
                    },
                    onSaveErrorShown = {},
                    deletion = PersonEditorDeletion({}, {}, {}, {}),
                    onFirstErrorRevealed = {
                        reveals++
                        state = state.copy(revealFirstError = false)
                    },
                )
            }
        }
    }

    private fun save() {
        compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.person_editor_save)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    @Test
    fun `a save without a name focuses the name, with its error, and opens the keyboard`() {
        show()
        save()

        compose.onNode(hasError(R.string.person_editor_name_required)).assertIsFocused().assertIsDisplayed()
        assertTrue(keyboardShown())
        assertEquals(1, reveals)
    }

    @Test
    fun `a shown error from before, as after rotation, focuses nothing`() {
        state = state.copy(showNameRequired = true)
        show()
        compose.onAllNodes(isFocused()).assertCountEquals(0)
    }

    @Test
    fun `saving again from another field focuses the name again`() {
        show()
        save()
        compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.person_editor_relationship)).performClick()
        compose.onNode(isFocused()).performTextInput("Brother")
        assertEquals(1, reveals)

        save()

        compose.onNode(hasError(R.string.person_editor_name_required)).assertIsFocused()
        assertEquals(2, reveals)
    }

    @Test
    fun `a named person saves and nothing is focused for it`() {
        state = state.copy(name = "Anna")
        show()
        save()
        assertEquals(1, saves)
        assertEquals(0, reveals)
        assertFalse(state.revealFirstError)
    }

    @Test
    @Config(qualifiers = "hu-w390dp-h640dp")
    fun `in Hungarian the focused name carries the Hungarian error`() {
        RuntimeEnvironment.setFontScale(2f)
        show()
        save()
        compose.onNode(hasError("Adj meg egy nevet")).assertIsFocused().assertIsDisplayed()
    }
}
