package app.giftiary.data.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class SignInNonceTest {

    @Test
    fun `the hash is SHA-256 of the raw nonce in lower-case hex`() {
        val nonce = SignInNonce.random()

        val expected = MessageDigest.getInstance("SHA-256")
            .digest(nonce.raw.toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(expected, nonce.hashed)
    }

    @Test
    fun `nonces are unpredictable, URL-safe and never printed`() {
        val nonces = List(100) { SignInNonce.random() }

        assertEquals(100, nonces.map { it.raw }.toSet().size)
        assertTrue(nonces.all { it.raw.matches(Regex("[A-Za-z0-9_-]{43}")) })
        assertFalse(nonces.first().raw in nonces.first().toString())
    }
}
