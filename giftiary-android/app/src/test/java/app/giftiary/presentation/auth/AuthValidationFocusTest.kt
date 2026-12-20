package app.giftiary.presentation.auth

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.giftiary.R
import app.giftiary.data.auth.ProviderSignInState
import app.giftiary.data.auth.RecoveryState
import app.giftiary.domain.repository.AuthProvider
import app.giftiary.domain.usecase.CredentialsInputError
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.hasError
import app.giftiary.testing.keyboardShown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A refused sign-in, sign-up, reset or new password moves focus to the first field with an error. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h640dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AuthValidationFocusTest {

    @get:Rule
    val compose = createComposeRule()

    private fun string(res: Int) = RuntimeEnvironment.getApplication().getString(res)

    private fun press(res: Int, scrolls: Boolean = true) {
        val button = compose.onAllNodes(hasText(string(res)) and hasClickAction()).onLast()
        // Sign-in and account creation scroll; the reset and new-password forms fit and do not.
        if (scrolls) button.performScrollTo()
        button.performClick()
        compose.waitForIdle()
    }

    @Test
    fun `an empty sign-in focuses the email, then with the email right the password`() {
        var state by mutableStateOf(CredentialsUiState())
        var answer = setOf(CredentialsInputError.EMAIL_REQUIRED, CredentialsInputError.PASSWORD_REQUIRED)
        compose.setContent {
            GiftiaryTheme {
                SignInContent(
                    state = state,
                    onEmailChange = {},
                    onPasswordChange = {},
                    onSubmit = { state = state.withInputErrors(answer) },
                    onCreateAccount = {},
                    onForgotPassword = {},
                    providers = AuthProvider.entries,
                    providerState = ProviderSignInState.Idle,
                    onProvider = {},
                    onFirstErrorRevealed = { state = state.copy(revealFirstError = false) },
                )
            }
        }
        press(R.string.auth_sign_in)
        compose.onNode(hasError(R.string.auth_error_email_required)).assertIsFocused().assertIsDisplayed()
        compose.onNode(hasError(R.string.auth_error_password_required)).assertIsNotFocused()
        assertTrue(keyboardShown())

        answer = setOf(CredentialsInputError.PASSWORD_REQUIRED)
        press(R.string.auth_sign_in)
        compose.onNode(hasError(R.string.auth_error_password_required)).assertIsFocused().assertIsDisplayed()
    }

    @Test
    fun `account creation with only a mismatched repeat focuses the repeat`() {
        var state by mutableStateOf(CreateAccountUiState())
        compose.setContent {
            GiftiaryTheme {
                CreateAccountContent(
                    state = state,
                    onEmailChange = {},
                    onPasswordChange = {},
                    onPasswordConfirmationChange = {},
                    onSubmit = {
                        state = state.copy(
                            credentials = state.credentials.withInputErrors(emptySet()),
                            confirmationError = CredentialsInputError.PASSWORDS_DO_NOT_MATCH,
                        )
                    },
                    onBack = {},
                    providers = AuthProvider.entries,
                    providerState = ProviderSignInState.Idle,
                    onProvider = {},
                    onFirstErrorRevealed = { state = state.copy(credentials = state.credentials.copy(revealFirstError = false)) },
                )
            }
        }
        press(R.string.auth_create_account)
        compose.onNode(hasError(R.string.auth_error_passwords_do_not_match)).assertIsFocused().assertIsDisplayed()
    }

    @Test
    fun `a reset link asked without an address focuses the address, each time`() {
        var state by mutableStateOf(ForgotPasswordUiState())
        var reveals = 0
        compose.setContent {
            GiftiaryTheme {
                ForgotPasswordContent(
                    state = state,
                    onEmailChange = {},
                    onSubmit = { state = state.copy(emailError = CredentialsInputError.EMAIL_REQUIRED, revealFirstError = true) },
                    onBack = {},
                    onFirstErrorRevealed = {
                        reveals++
                        state = state.copy(revealFirstError = false)
                    },
                )
            }
        }
        press(R.string.auth_send_reset_link, scrolls = false)
        press(R.string.auth_send_reset_link, scrolls = false)
        compose.onNode(hasError(R.string.auth_error_email_required)).assertIsFocused()
        assertEquals(2, reveals)
    }

    @Test
    fun `a new password whose repeat is missing focuses the repeat`() {
        var input by mutableStateOf(NewPasswordInput(password = "correct horse"))
        compose.setContent {
            GiftiaryTheme {
                RecoveryContent(
                    state = RecoveryState.ChoosingPassword(),
                    input = input,
                    actions = RecoveryActions(
                        onPasswordChange = {},
                        onConfirmationChange = {},
                        onSubmit = { input = input.copy(confirmationError = CredentialsInputError.CONFIRMATION_REQUIRED, revealFirstError = true) },
                        onRetry = {},
                        onLeave = {},
                        onSignOutOtherAccount = {},
                        onFirstErrorRevealed = { input = input.copy(revealFirstError = false) },
                    ),
                )
            }
        }
        press(R.string.auth_save_new_password, scrolls = false)
        compose.onNode(hasError(R.string.auth_error_confirmation_required)).assertIsFocused()
    }
}
