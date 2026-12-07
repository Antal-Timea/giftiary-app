package app.giftiary.testing

import android.content.Context
import app.giftiary.data.auth.GoogleIdTokens
import app.giftiary.domain.repository.AuthError
import app.giftiary.domain.repository.AuthException
import kotlinx.coroutines.CompletableDeferred

/** Sign in with Google's sheet: the chosen account answers with [idToken] unless [failure] is set. */
class FakeGoogleIdTokens : GoogleIdTokens {

    var idToken = "google-id-token"

    /** Thrown as an [AuthException] by the next sheets, e.g. [AuthError.CANCELLED] when closed. */
    var failure: AuthError? = null

    /** While set, the sheet stays open until it completes. */
    var gate: CompletableDeferred<Unit>? = null

    /** The hashed nonces the sheet was opened with. */
    val hashedNonces = mutableListOf<String>()

    var clearStateCalls = 0

    override suspend fun idToken(activity: Context, hashedNonce: String): String {
        hashedNonces += hashedNonce
        gate?.await()
        failure?.let { throw AuthException(it) }
        return idToken
    }

    override suspend fun clearState() {
        clearStateCalls++
    }
}
