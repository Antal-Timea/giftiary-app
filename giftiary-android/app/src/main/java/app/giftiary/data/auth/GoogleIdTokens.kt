package app.giftiary.data.auth

import android.content.Context
import android.util.Log
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.Credential
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import app.giftiary.BuildConfig
import app.giftiary.domain.repository.AuthError
import app.giftiary.domain.repository.AuthException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import javax.inject.Inject

/** Google ID tokens from Credential Manager's Sign in with Google, for Supabase to verify. */
interface GoogleIdTokens {

    /**
     * Shows Sign in with Google over [activity] and returns the chosen account's ID token, with
     * [hashedNonce] signed into it.
     *
     * @throws AuthException [AuthError.CANCELLED] when the user closes it, [AuthError.PROVIDER_FAILED] otherwise.
     */
    suspend fun idToken(activity: Context, hashedNonce: String): String

    /** Lets the next sign-in offer every account again instead of the last one. Never throws. */
    suspend fun clearState()
}

class CredentialManagerGoogleIdTokens @Inject constructor(
    @ApplicationContext private val appContext: Context,
) : GoogleIdTokens {

    private val credentialManager by lazy { CredentialManager.create(appContext) }

    // Credential Manager uses the activity only to launch its own UI in Giftiary's task; the answer
    // comes back to this call, not to the activity. So the activity being recreated while the sheet
    // is open does not cancel the sign-in, as long as the caller's scope outlives the activity. The
    // old activity stays referenced until the sheet answers.
    override suspend fun idToken(activity: Context, hashedNonce: String): String {
        val option = GetSignInWithGoogleOption.Builder(BuildConfig.GOOGLE_SERVER_CLIENT_ID)
            .setNonce(hashedNonce)
            .build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val response = try {
            credentialManager.getCredential(activity, request)
        } catch (e: GetCredentialCancellationException) {
            throw AuthException(AuthError.CANCELLED, e)
        } catch (e: NoCredentialException) {
            // No account the sheet could offer, e.g. Google Play services cannot add one here.
            Log.w(TAG, "Sign in with Google found no account")
            throw AuthException(AuthError.PROVIDER_FAILED, e)
        } catch (e: GetCredentialException) {
            // The type only: the message may echo request details.
            Log.w(TAG, "Sign in with Google failed: ${e.type}")
            throw AuthException(AuthError.PROVIDER_FAILED, e)
        }
        return googleIdToken(response.credential)
    }

    override suspend fun clearState() {
        try {
            credentialManager.clearCredentialState(ClearCredentialStateRequest())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Signing out still succeeds: the next sign-in may just suggest the last account first.
            Log.w(TAG, "Clearing the credential state failed: ${e::class.simpleName}")
        }
    }

    private companion object {
        const val TAG = "GoogleIdTokens"
    }
}

/** The ID token in a Sign in with Google answer. */
internal fun googleIdToken(credential: Credential): String {
    if (credential !is CustomCredential || credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
        throw AuthException(AuthError.PROVIDER_FAILED)
    }
    return try {
        GoogleIdTokenCredential.createFrom(credential.data).idToken
    } catch (_: GoogleIdTokenParsingException) {
        // Without the cause: it may quote the token it could not parse.
        throw AuthException(AuthError.PROVIDER_FAILED)
    }
}
