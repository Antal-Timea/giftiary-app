package app.giftiary.data.auth

import app.giftiary.domain.model.AuthState
import app.giftiary.domain.repository.AuthError
import app.giftiary.domain.repository.AuthProvider
import app.giftiary.testing.FakeAuthRepository
import app.giftiary.testing.FakeFeatureFlagRemote
import app.giftiary.testing.FakeGoogleIdTokens
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.security.MessageDigest

/** Google signs in natively: Credential Manager's sheet, then the ID token for a Supabase session. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class NativeGoogleSignInTest {

    private val auth = FakeAuthRepository().apply { state.value = AuthState.SignedOut }
    private val sheet = FakeGoogleIdTokens()
    private val activity = RuntimeEnvironment.getApplication()

    private fun signIn(vararg enabled: AuthProvider = arrayOf(AuthProvider.GOOGLE)) =
        ProviderSignIn(auth, EnabledAuthProviders(enabled.toSet()), FakeFeatureFlagRemote(), sheet)

    private fun TestScope.start(signIn: ProviderSignIn) =
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { signIn.signInWithGoogle(activity) }

    @Test
    fun `the account's ID token signs in with the nonce Google was given, hashed`() = runTest {
        val signIn = signIn()

        signIn.signInWithGoogle(activity)

        val (idToken, rawNonce) = auth.googleCalls.single()
        assertEquals("google-id-token", idToken)
        assertEquals(sha256Hex(rawNonce), sheet.hashedNonces.single())
        assertTrue("lower-case hex", sheet.hashedNonces.single().matches(Regex("[0-9a-f]{64}")))
        assertEquals(AuthState.SignedIn(auth.callbackUser), auth.state.value)
        assertEquals(ProviderSignInState.Idle, signIn.state.value)
    }

    @Test
    fun `each attempt has its own nonce`() = runTest {
        val signIn = signIn()

        signIn.signInWithGoogle(activity)
        signIn.signInWithGoogle(activity)

        val (first, second) = auth.googleCalls.map { it.second }
        assertNotEquals(first, second)
    }

    @Test
    fun `the sign-in is under way while the sheet is open, then while the token is exchanged`() = runTest {
        val signIn = signIn()
        val sheetOpen = CompletableDeferred<Unit>().also { sheet.gate = it }
        val exchanging = CompletableDeferred<Unit>().also { auth.gate = it }
        start(signIn)
        assertEquals(ProviderSignInState.Launching(AuthProvider.GOOGLE), signIn.state.value)

        sheetOpen.complete(Unit)
        assertEquals(ProviderSignInState.Exchanging, signIn.state.value)

        exchanging.complete(Unit)
        assertEquals(ProviderSignInState.Idle, signIn.state.value)
    }

    @Test
    fun `a second tap while the sheet is open opens nothing more`() = runTest {
        val signIn = signIn()
        val sheetOpen = CompletableDeferred<Unit>().also { sheet.gate = it }
        start(signIn)

        signIn.signInWithGoogle(activity)
        sheetOpen.complete(Unit)

        assertEquals(1, sheet.hashedNonces.size)
        assertEquals(1, auth.googleCalls.size)
    }

    @Test
    fun `the app resuming or a callback link while the sheet is open does not end it`() = runTest {
        val signIn = signIn()
        val sheetOpen = CompletableDeferred<Unit>().also { sheet.gate = it }
        start(signIn)

        // The sheet pauses and resumes the activity; no browser and no callback link is involved.
        signIn.onAppResumed()
        signIn.onCallbackFailed(AuthError.CANCELLED)
        signIn.onBrowserMissing()
        assertEquals(ProviderSignInState.Launching(AuthProvider.GOOGLE), signIn.state.value)

        sheetOpen.complete(Unit)
        assertEquals(AuthState.SignedIn(auth.callbackUser), auth.state.value)
    }

    @Test
    fun `closing the sheet is a cancellation the same button retries`() = runTest {
        val signIn = signIn()
        sheet.failure = AuthError.CANCELLED

        signIn.signInWithGoogle(activity)

        assertEquals(ProviderSignInState.Failed(AuthError.CANCELLED), signIn.state.value)
        assertTrue("nothing is exchanged", auth.googleCalls.isEmpty())
        assertEquals(AuthState.SignedOut, auth.state.value)

        sheet.failure = null
        signIn.signInWithGoogle(activity)
        assertEquals(ProviderSignInState.Idle, signIn.state.value)
        assertEquals(AuthState.SignedIn(auth.callbackUser), auth.state.value)
    }

    @Test
    fun `a sheet that fails is a provider failure`() = runTest {
        val signIn = signIn()
        sheet.failure = AuthError.PROVIDER_FAILED

        signIn.signInWithGoogle(activity)

        assertEquals(ProviderSignInState.Failed(AuthError.PROVIDER_FAILED), signIn.state.value)
        assertTrue(auth.googleCalls.isEmpty())
    }

    @Test
    fun `a token Supabase does not exchange is reported, worth retrying or as a provider failure`() = runTest {
        listOf(
            AuthError.NETWORK_UNAVAILABLE to AuthError.NETWORK_UNAVAILABLE,
            AuthError.RATE_LIMITED to AuthError.RATE_LIMITED,
            AuthError.INVALID_CREDENTIALS to AuthError.PROVIDER_FAILED,
            AuthError.UNKNOWN to AuthError.PROVIDER_FAILED,
        ).forEach { (error, shown) ->
            val signIn = signIn()
            auth.googleFailure = error

            signIn.signInWithGoogle(activity)

            assertEquals("$error", ProviderSignInState.Failed(shown), signIn.state.value)
            assertEquals(AuthState.SignedOut, auth.state.value)
        }
    }

    @Test
    fun `a token that arrives after someone else signed in is dropped quietly`() = runTest {
        val signIn = signIn()
        // E.g. a confirmation or recovery link was exchanged while the sheet was open.
        auth.googleFailure = AuthError.SIGNED_IN_ALREADY

        signIn.signInWithGoogle(activity)

        assertEquals(ProviderSignInState.Idle, signIn.state.value)
    }

    @Test
    fun `an abandoned sign-in leaves nothing under way`() = runTest {
        val signIn = signIn()
        sheet.gate = CompletableDeferred()
        val job = start(signIn)

        // E.g. the sign-in screen left before the sheet answered.
        job.cancel()

        assertEquals(ProviderSignInState.Idle, signIn.state.value)
    }

    @Test
    fun `Google never starts when this build does not offer it`() = runTest {
        val signIn = signIn(AuthProvider.FACEBOOK)

        signIn.signInWithGoogle(activity)

        assertTrue(sheet.hashedNonces.isEmpty())
        assertEquals(ProviderSignInState.Idle, signIn.state.value)
    }

    private fun sha256Hex(value: String) =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}
