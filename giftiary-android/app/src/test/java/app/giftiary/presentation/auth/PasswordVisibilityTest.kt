package app.giftiary.presentation.auth

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import app.giftiary.data.auth.ProviderSignInState
import app.giftiary.domain.model.AuthState
import app.giftiary.domain.usecase.SignUpUseCase
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.FakeAuthRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Show / hide on the password fields of sign-in and account creation, driven through the real form state. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h1600dp")
class PasswordVisibilityTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val repository = FakeAuthRepository().apply { state.value = AuthState.SignedOut }
    private lateinit var navController: NavHostController
    private var signIn by mutableStateOf(CredentialsUiState())
    private var signInSubmits = 0

    /** Sign-in → create account, each form owning its state the way the auth graph scopes it. */
    private fun showApp() {
        compose.setContent {
            navController = rememberNavController()
            GiftiaryTheme {
                NavHost(navController, startDestination = "sign-in") {
                    composable("sign-in") {
                        SignInContent(
                            state = signIn,
                            onEmailChange = { signIn = signIn.copy(email = it) },
                            onPasswordChange = { signIn = signIn.copy(password = it) },
                            onSubmit = { signInSubmits++ },
                            onCreateAccount = {},
                            onForgotPassword = {},
                            providers = emptyList(),
                            providerState = ProviderSignInState.Idle,
                            onProvider = {},
                        )
                    }
                    composable("create-account") { CreateAccount() }
                }
            }
        }
        openCreateAccount()
    }

    @Composable
    private fun CreateAccount() {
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

    private fun openCreateAccount() {
        compose.runOnIdle { navController.navigate("create-account") }
        compose.waitForIdle()
    }

    // Email, password, confirmation, in that order on the form.
    private fun password() = compose.onAllNodes(hasSetTextAction())[1]
    private fun confirmation() = compose.onAllNodes(hasSetTextAction())[2]

    /** What the field draws: dots while hidden, the typed text once shown. */
    private fun SemanticsNodeInteraction.drawn(): String =
        fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun dots(text: String) = "•".repeat(text.length)

    private val secure: Boolean
        get() = compose.runOnIdle { compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }

    private fun type(password: String, confirmation: String) {
        password().performTextInput(password)
        confirmation().performTextInput(confirmation)
    }

    @Test
    fun `both passwords start hidden, each with its own show control`() {
        showApp()
        type("long enough", "long enuogh")

        assertEquals(dots("long enough"), password().drawn())
        assertEquals(dots("long enuogh"), confirmation().drawn())
        compose.onNodeWithContentDescription("Show password").assertExists()
        compose.onNodeWithContentDescription("Show confirmed password").assertExists()
        assertFalse(secure)
    }

    @Test
    fun `each control shows and hides only its own field, keeping what was typed`() {
        showApp()
        type("long enough", "long enuogh")

        compose.onNodeWithContentDescription("Show password").performClick()
        assertEquals("long enough", password().drawn())
        assertEquals(dots("long enuogh"), confirmation().drawn())

        compose.onNodeWithContentDescription("Show confirmed password").performClick()
        assertEquals("long enuogh", confirmation().drawn())
        assertEquals("long enough", password().drawn())

        compose.onNodeWithContentDescription("Hide password").performClick()
        assertEquals(dots("long enough"), password().drawn())
        assertEquals("long enuogh", confirmation().drawn())

        // Typing after a toggle continues the same value.
        password().performTextInput("!")
        compose.onNodeWithContentDescription("Show password").performClick()
        assertEquals("long enough!", password().drawn())
    }

    @Test
    fun `the control's spoken name follows what it will do`() {
        showApp()

        compose.onNodeWithContentDescription("Show password").performClick()
        compose.onNodeWithContentDescription("Show password").assertDoesNotExist()
        compose.onNodeWithContentDescription("Hide password").assertExists()
        compose.onNodeWithContentDescription("Show confirmed password").assertExists()

        compose.onNodeWithContentDescription("Show confirmed password").performClick()
        compose.onNodeWithContentDescription("Hide confirmed password").performClick()
        compose.onNodeWithContentDescription("Show confirmed password").assertExists()
    }

    @Test
    @Config(qualifiers = "hu-w390dp-h1600dp")
    fun `the control is named in Hungarian`() {
        showApp()

        compose.onNodeWithContentDescription("Jelszó megjelenítése").performClick()
        compose.onNodeWithContentDescription("Jelszó elrejtése").assertExists()
        compose.onNodeWithContentDescription("Megerősített jelszó megjelenítése").performClick()
        compose.onNodeWithContentDescription("Megerősített jelszó elrejtése").assertExists()
    }

    @Test
    fun `a mismatch is still refused and said, with both passwords shown`() {
        showApp()
        compose.onNodeWithText("Email").performTextInput("anna@example.com")
        type("long enough", "long enuogh")
        compose.onNodeWithContentDescription("Show password").performClick()
        compose.onNodeWithContentDescription("Show confirmed password").performClick()

        compose.onAllNodesWithText("Create account")[1].performClick()
        compose.waitForIdle()

        compose.onNodeWithText("The passwords do not match.").assertExists()
        assertTrue(repository.signUpCalls.isEmpty())
        assertEquals("long enough", password().drawn())
        assertEquals("long enuogh", confirmation().drawn())
    }

    @Test
    fun `a shown password keeps the screen out of screenshots until it is hidden again`() {
        showApp()

        compose.onNodeWithContentDescription("Show password").performClick()
        assertTrue(secure)
        compose.onNodeWithContentDescription("Show confirmed password").performClick()
        compose.onNodeWithContentDescription("Hide password").performClick()
        assertTrue("the confirmation is still shown", secure)
        compose.onNodeWithContentDescription("Hide confirmed password").performClick()
        assertFalse(secure)
    }

    @Test
    fun `leaving and reopening account creation starts empty and hidden again`() {
        showApp()
        type("long enough", "long enuogh")
        compose.onNodeWithContentDescription("Show password").performClick()
        compose.onNodeWithContentDescription("Show confirmed password").performClick()

        compose.runOnIdle { navController.popBackStack() }
        compose.waitForIdle()
        assertFalse("leaving lifts the screenshot block", secure)
        // Back on sign-in, whose own password control starts hidden.
        compose.onNodeWithContentDescription("Show confirmed password").assertDoesNotExist()
        compose.onNodeWithContentDescription("Hide password").assertDoesNotExist()

        openCreateAccount()
        assertEquals("", password().drawn())
        assertEquals("", confirmation().drawn())
        compose.onNodeWithContentDescription("Show password").assertExists()
        compose.onNodeWithContentDescription("Show confirmed password").assertExists()
        password().performTextInput("again")
        assertEquals(dots("again"), password().drawn())
    }

    private fun showSignIn() {
        showApp()
        compose.runOnIdle { navController.popBackStack() }
        compose.waitForIdle()
    }

    // Email, then password, on sign-in.
    private fun signInPassword() = compose.onAllNodes(hasSetTextAction())[1]

    @Test
    fun `sign-in's password starts hidden and its control shows and hides it, keeping what was typed`() {
        showSignIn()
        signInPassword().performTextInput("long enough")
        assertEquals(dots("long enough"), signInPassword().drawn())
        assertFalse(secure)

        compose.onNodeWithContentDescription("Show password").performClick()
        assertEquals("long enough", signInPassword().drawn())
        compose.onNodeWithContentDescription("Show password").assertDoesNotExist()
        assertTrue(secure)

        signInPassword().performTextInput("!")
        assertEquals("long enough!", signInPassword().drawn())

        compose.onNodeWithContentDescription("Hide password").performClick()
        assertEquals(dots("long enough!"), signInPassword().drawn())
        assertEquals("long enough!", signIn.password)
        assertFalse(secure)
    }

    @Test
    fun `sign-in still submits from the keyboard with the password shown`() {
        showSignIn()
        signInPassword().performTextInput("long enough")
        compose.onNodeWithContentDescription("Show password").performClick()

        signInPassword().performImeAction()

        assertEquals(1, signInSubmits)
        assertEquals("long enough", signInPassword().drawn())
    }

    @Test
    @Config(qualifiers = "hu-w390dp-h1600dp")
    fun `sign-in's control is named in Hungarian`() {
        showSignIn()

        compose.onNodeWithContentDescription("Jelszó megjelenítése").performClick()
        compose.onNodeWithContentDescription("Jelszó elrejtése").assertExists()
    }

    @Test
    fun `leaving sign-in with the password shown lifts the block, and coming back it is hidden`() {
        showSignIn()
        signInPassword().performTextInput("long enough")
        compose.onNodeWithContentDescription("Show password").performClick()
        assertTrue(secure)

        openCreateAccount()
        assertFalse("account creation shows nothing yet", secure)

        compose.runOnIdle { navController.popBackStack() }
        compose.waitForIdle()
        assertEquals(dots("long enough"), signInPassword().drawn())
        compose.onNodeWithContentDescription("Show password").assertExists()
        assertFalse(secure)
    }
}
