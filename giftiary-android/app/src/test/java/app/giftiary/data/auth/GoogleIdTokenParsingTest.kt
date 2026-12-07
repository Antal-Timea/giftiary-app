package app.giftiary.data.auth

import android.os.Bundle
import androidx.credentials.CustomCredential
import androidx.credentials.PasswordCredential
import app.giftiary.domain.repository.AuthError
import app.giftiary.domain.repository.AuthException
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Base64

/** The ID token read from what Sign in with Google answers. */
@RunWith(RobolectricTestRunner::class)
class GoogleIdTokenParsingTest {

    private fun part(json: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())

    private val token = "${part("""{"alg":"RS256"}""")}.${part("""{"sub":"1","email":"anna@example.com"}""")}.signature"

    private fun googleAnswer(idToken: String?) = CustomCredential(
        GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL,
        Bundle().apply {
            putString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_ID", "anna@example.com")
            putString("com.google.android.libraries.identity.googleid.BUNDLE_KEY_ID_TOKEN", idToken)
        },
    )

    @Test
    fun `a Google answer gives its ID token`() {
        assertEquals(token, googleIdToken(googleAnswer(token)))
    }

    @Test
    fun `any other answer is a provider failure`() {
        val failure = runCatching { googleIdToken(PasswordCredential("anna@example.com", "password")) }.exceptionOrNull()

        assertEquals(AuthError.PROVIDER_FAILED, (failure as AuthException).error)
    }

    @Test
    fun `an answer that cannot be read is a provider failure that does not quote it`() {
        val failure = runCatching { googleIdToken(googleAnswer(null)) }.exceptionOrNull()

        assertEquals(AuthError.PROVIDER_FAILED, (failure as AuthException).error)
        assertEquals(null, failure.cause)
        assertFalse(failure.stackTraceToString().contains("anna@example.com"))
    }
}
