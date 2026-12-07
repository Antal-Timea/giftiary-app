package app.giftiary.data.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * A one-time value tying a Google ID token to one sign-in attempt, so a token captured elsewhere
 * cannot be replayed. Google signs [hashed] into the token; Supabase gets [raw], hashes it the same
 * way and compares.
 */
class SignInNonce private constructor(val raw: String) {

    /** SHA-256 of [raw], as lower-case hex. */
    val hashed: String = MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    // Never printed: it is half of what lets a token be used.
    override fun toString() = "SignInNonce"

    companion object {
        private val random = SecureRandom()

        fun random(): SignInNonce {
            val bytes = ByteArray(32).also(random::nextBytes)
            return SignInNonce(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
        }
    }
}
