package app.giftiary.presentation.profile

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
import app.giftiary.R
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.hasError
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A display name that cannot be saved puts focus back on the name. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EditProfileValidationFocusTest {

    @get:Rule
    val compose = createComposeRule()

    private var state by mutableStateOf(EditProfileUiState(profile = ProfileContent.Loaded(saved = "Anna"), nameInput = "An\nna"))

    private fun show() {
        compose.setContent {
            GiftiaryTheme {
                EditProfileContent(
                    state = state,
                    actions = EditProfileActions(
                        onBack = {},
                        onNameChange = {},
                        onSave = { state = state.copy(inputInvalid = true, revealFirstError = true) },
                        onRetry = {},
                        onMessageShown = {},
                        onFirstErrorRevealed = { state = state.copy(revealFirstError = false) },
                    ),
                    avatar = EditProfileAvatarActions(),
                )
            }
        }
    }

    @Test
    fun `a refused name is focused with its error`() {
        show()
        compose.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.settings_save_name)).performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNode(hasError(R.string.settings_display_name_invalid)).assertIsFocused().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "hu-w390dp-h640dp")
    fun `the error is still shown, not focused, when the screen comes back`() {
        state = state.copy(inputInvalid = true)
        show()
        compose.onNode(hasError("Sortörés nélküli nevet adj meg.")).assertExists()
        compose.onAllNodes(isFocused()).assertCountEquals(0)
    }
}
