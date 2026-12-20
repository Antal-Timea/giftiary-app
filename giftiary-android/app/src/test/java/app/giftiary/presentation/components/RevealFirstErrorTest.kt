package app.giftiary.presentation.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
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
import org.robolectric.annotation.Config

/** The shared failed-save focus pattern, on a form taller than the screen. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp")
class RevealFirstErrorTest {

    @get:Rule
    val compose = createComposeRule()

    private var reveal by mutableStateOf(false)
    private var nameError by mutableStateOf<String?>(null)
    private var monthError by mutableStateOf<String?>(null)
    private var revealed = 0
    private var recompose by mutableIntStateOf(0)
    private var nameShown by mutableStateOf(true)

    private fun show() {
        compose.setContent {
            val name = rememberErrorFocus()
            val month = rememberErrorFocus()
            var text by remember { mutableStateOf("") }
            recompose.let { }
            GiftiaryTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    GiftiaryDropdownField(
                        label = "Month",
                        options = listOf("May"),
                        selected = null,
                        optionLabel = { it },
                        onSelect = {},
                        modifier = Modifier.errorFocus(month),
                        errorMessage = monthError,
                    )
                    // Pushes the name field below the screen.
                    Spacer(Modifier.height(1200.dp))
                    if (nameShown) {
                        GiftiaryTextField(
                            value = text,
                            onValueChange = { text = it },
                            label = "Name",
                            modifier = Modifier.errorFocus(name),
                            errorMessage = nameError,
                        )
                    }
                }
                RevealFirstError(reveal, onRevealed = { reveal = false; revealed++ }, (monthError != null) to month, (nameError != null) to name)
            }
        }
    }

    private fun failSave(name: String? = null, month: String? = null) {
        nameError = name
        monthError = month
        reveal = true
        compose.waitForIdle()
    }

    @Test
    fun `a failed save focuses the invalid field below the screen, brings it into view and is consumed`() {
        show()
        compose.onNodeWithText("Name").assertIsNotFocused()

        failSave(name = "Enter a name")

        compose.onNode(hasError("Enter a name")).assertIsFocused().assertIsDisplayed()
        assertTrue("a text field opens the keyboard for the fix", keyboardShown())
        assertEquals(1, revealed)
        assertFalse(reveal)
    }

    @Test
    fun `the first invalid field in reading order wins, and a selector takes focus without the keyboard or its menu`() {
        show()

        failSave(name = "Enter a name", month = "Choose a month")

        compose.onNode(hasError("Choose a month")).assertIsFocused()
        compose.onNode(hasError("Enter a name")).assertIsNotFocused()
        compose.onNodeWithText("May").assertDoesNotExist()
        assertFalse("no keyboard for a selector", keyboardShown())
    }

    @Test
    fun `recomposition and typing never move focus again, a new failed save with the same error does`() {
        show()
        failSave(name = "Enter a name", month = "Choose a month")
        compose.onNode(hasError("Choose a month")).assertIsFocused()

        // The user moves on to the name and types; the month error is still shown.
        compose.onNode(hasError("Enter a name")).performTextInput("Anna")
        recompose++
        compose.waitForIdle()
        compose.onNode(hasError("Enter a name")).assertIsFocused()
        assertEquals(1, revealed)

        failSave(name = "Enter a name", month = "Choose a month")
        compose.onNode(hasError("Choose a month")).assertIsFocused()
        assertEquals(2, revealed)
    }

    @Test
    fun `fixing the first error sends the next failed save to the next one`() {
        show()
        failSave(name = "Enter a name", month = "Choose a month")
        compose.onNode(hasError("Choose a month")).assertIsFocused()

        failSave(name = "Enter a name")
        compose.onNode(hasError("Enter a name")).assertIsFocused().assertIsDisplayed()
    }

    @Test
    fun `saving again while the focused field is scrolled away brings it back into view`() {
        show()
        failSave(name = "Enter a name")
        compose.onNode(hasError("Enter a name")).assertIsFocused().assertIsDisplayed()

        // The user scrolls up to the top to press Save, leaving focus where it is.
        compose.onNodeWithText("Month").performScrollTo()
        compose.onNode(hasError("Enter a name")).assertIsFocused().assertIsNotDisplayed()

        failSave(name = "Enter a name")

        compose.onNode(hasError("Enter a name")).assertIsFocused().assertIsDisplayed()
        assertEquals(2, revealed)
    }

    @Test
    fun `moving from a text field with the keyboard open to an invalid selector hides the keyboard`() {
        show()
        // A first failed save leaves the user typing in the name, with the keyboard open.
        failSave(name = "Enter a name")
        assertTrue(keyboardShown())

        failSave(month = "Choose a month")

        compose.onNode(hasError("Choose a month")).assertIsFocused().assertIsDisplayed()
        assertFalse("a selector is not typed into", keyboardShown())
    }

    @Test
    fun `a field that is not there ends the request once, with no retry and nothing left over`() {
        show()
        nameShown = false
        failSave(name = "Enter a name")

        compose.onAllNodes(isFocused()).assertCountEquals(0)
        assertEquals(1, revealed)
        assertFalse(reveal)

        // The field comes back, as when a section opens: nothing left over moves focus.
        nameShown = true
        recompose++
        compose.waitForIdle()
        compose.onNodeWithText("Name").assertIsNotFocused()
        assertEquals(1, revealed)
    }

    @Test
    fun `two refusals within one frame are one request`() {
        show()
        compose.mainClock.autoAdvance = false
        nameError = "Enter a name"
        reveal = true
        reveal = false
        reveal = true
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()

        compose.onNode(hasError("Enter a name")).assertIsFocused()
        assertEquals(1, revealed)
    }

    @Test
    fun `without an error nothing is focused, and the request is still consumed`() {
        show()
        failSave()
        compose.onNodeWithText("Name").assertIsNotFocused()
        assertEquals(1, revealed)
    }

}
