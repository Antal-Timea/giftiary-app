package app.giftiary.presentation.auth

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.giftiary.R
import app.giftiary.data.auth.ProviderSignInState
import app.giftiary.data.auth.RecoveryState
import app.giftiary.domain.model.AuthState
import app.giftiary.domain.usecase.CredentialsInputError
import app.giftiary.domain.usecase.MIN_PASSWORD_LENGTH
import app.giftiary.domain.usecase.SignUpUseCase
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.FakeAuthRepository
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The password rule stays written under the new-password field, while typing and with an error. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h1600dp")
class PasswordGuidanceTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val repository = FakeAuthRepository().apply { state.value = AuthState.SignedOut }

    private val rule: String
        get() = compose.activity.resources.getQuantityString(R.plurals.auth_password_hint, MIN_PASSWORD_LENGTH, MIN_PASSWORD_LENGTH)

    private fun password() = compose.onAllNodes(hasSetTextAction())[1]

    private fun showCreateAccount() {
        compose.setContent {
            GiftiaryTheme {
                val viewModel = viewModel { CreateAccountViewModel(SignUpUseCase(repository)) }
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                CreateAccountContent(
                    state = state,
                    onEmailChange = viewModel::onEmailChange,
                    onPasswordChange = viewModel::onPasswordChange,
                    onPasswordConfirmationChange = viewModel::onPasswordConfirmationChange,
                    onSubmit = viewModel::submit,
                    onBack = {},
                    providers = emptyList(),
                    providerState = ProviderSignInState.Idle,
                    onProvider = {},
                )
            }
        }
    }

    /** Written once, on the field itself (not as a placeholder), and read with it. */
    private fun assertRuleOnPassword() {
        compose.onAllNodesWithText(rule, useUnmergedTree = true).assertCountEquals(1)
        password().assert(hasText(rule))
        compose.onAllNodesWithText(rule, useUnmergedTree = true)[0].assertIsDisplayed()
    }

    @Test
    fun `account creation shows the rule before, while and after typing, and with the error`() {
        showCreateAccount()
        assertRuleOnPassword()

        password().performTextInput("short")
        assertRuleOnPassword()

        compose.onAllNodesWithText("Create account")[1].performClick()
        compose.waitForIdle()
        password().assert(hasText("at least", substring = true, ignoreCase = true))
        compose.onAllNodesWithText(rule, useUnmergedTree = true).assertCountEquals(1)
        assertTrue(repository.signUpCalls.isEmpty())
    }

    @Test
    @Config(qualifiers = "hu-w390dp-h1600dp")
    fun `the rule is written in Hungarian`() {
        showCreateAccount()
        password().performTextInput("rövid")
        assertTrue(rule.startsWith("Legalább"))
        assertRuleOnPassword()
    }

    @Test
    fun `at twice the text size the rule is still shown in full`() {
        RuntimeEnvironment.setFontScale(2f)
        showCreateAccount()
        password().performTextInput("short")
        assertRuleOnPassword()
    }

    @Test
    fun `recovery shows the rule while typing and with an error`() {
        var input by mutableStateOf(NewPasswordInput())
        compose.setContent {
            GiftiaryTheme {
                RecoveryContent(
                    state = RecoveryState.ChoosingPassword(),
                    input = input,
                    actions = RecoveryActions({ input = input.copy(password = it) }, {}, {}, {}, {}, {}),
                )
            }
        }
        val newPassword = compose.onAllNodes(hasSetTextAction())[0]
        newPassword.assert(hasText(rule))

        newPassword.performTextInput("short")
        newPassword.assert(hasText(rule))

        input = input.copy(passwordError = CredentialsInputError.PASSWORD_TOO_SHORT)
        compose.waitForIdle()
        newPassword.assert(hasText(rule))
        compose.onAllNodesWithText(rule, useUnmergedTree = true).assertCountEquals(1)
    }
}
