package app.giftiary.data.auth

import app.giftiary.domain.repository.AuthError
import app.giftiary.domain.repository.AuthException
import app.giftiary.testing.AwaitableCodeVerifierCache
import app.giftiary.testing.FakeGoogleIdTokens
import app.giftiary.testing.noProviderPages
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.CodeVerifierCache
import io.github.jan.supabase.auth.FlowType
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.createSupabaseClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import java.util.Collections
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * supabase-kt stores a new PKCE verifier after the request that prepared it has returned. These
 * hold that save back on purpose, so the recovery tests' wait is shown to be needed and sufficient.
 */
@OptIn(SupabaseInternal::class)
@RunWith(RobolectricTestRunner::class)
class PkceVerifierSaveTest {

    private val held = HeldSaves()
    private val verifiers = AwaitableCodeVerifierCache(held)
    private val recovered = UUID.randomUUID()
    private val requests = Collections.synchronizedList(mutableListOf<HttpRequestData>())
    private val engine = MockEngine { request ->
        requests += request
        val body = if (request.url.encodedPath.endsWith("/recover")) "{}" else sessionJson(recovered)
        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
    }
    private val auth: Auth = createSupabaseClient("https://example.supabase.co", "publishable-key") {
        httpEngine = engine
        install(Auth) {
            sessionManager = MemorySessionManager()
            codeVerifierCache = verifiers
            autoLoadFromStorage = false
            autoSetupPlatform = false
            alwaysAutoRefresh = false
            flowType = FlowType.PKCE
            scheme = AUTH_CALLBACK_SCHEME
            host = AUTH_CALLBACK_HOST
            defaultRedirectUrl = AUTH_CALLBACK_URL
        }
    }.auth
    private val repository = SupabaseAuthRepository(auth, noProviderPages(), FakeGoogleIdTokens())

    @After
    fun tearDown() {
        engine.close()
    }

    @Test
    fun `a recovery code exchanged before the verifier is saved fails, and savedBy waits for the save`() = runTest {
        val reset = async(Dispatchers.Default) { verifiers.savedBy { repository.requestPasswordReset("anna@example.com") } }
        realTime { held.entered.receive() }

        val early = runCatching { repository.exchangeRecoveryCode("recovery-code") }.exceptionOrNull()
        assertEquals("the race the recovery tests wait out", AuthError.UNKNOWN, (early as AuthException).error)
        assertTrue(requests.none { it.url.encodedPath.endsWith("/token") })
        assertFalse(reset.isCompleted)

        held.release.send(Unit)
        reset.await()
        repository.exchangeRecoveryCode("recovery-code")

        assertEquals(recovered.toString(), auth.currentSessionOrNull()?.user?.id)
    }

    @Test
    fun `a save completed before the request never satisfies it`() = runTest {
        held.release.send(Unit)
        verifiers.saveCodeVerifier("earlier")

        val waited = runCatching { verifiers.savedBy(timeout = 200.milliseconds) { } }.exceptionOrNull()

        assertTrue("$waited", waited is TimeoutCancellationException)
    }

    @Test
    fun `a save that fails or is cancelled never lets a test through`() = runTest {
        val failing = AwaitableCodeVerifierCache(object : CodeVerifierCache by MemoryCodeVerifierCache() {
            override suspend fun saveCodeVerifier(codeVerifier: String) = throw IOException("disk full")
        })
        val failed = runCatching {
            failing.savedBy(timeout = 200.milliseconds) { launch { runCatching { failing.saveCodeVerifier("v") } } }
        }.exceptionOrNull()
        assertTrue("$failed", failed is TimeoutCancellationException)

        val cancelled = runCatching {
            verifiers.savedBy(timeout = 200.milliseconds) {
                val save = launch(Dispatchers.Default) { verifiers.saveCodeVerifier("v") }
                realTime { held.entered.receive() }
                save.cancel()
            }
        }.exceptionOrNull()
        assertTrue("$cancelled", cancelled is TimeoutCancellationException)
    }

    /** Lets each save through only when the test releases it. */
    private class HeldSaves : CodeVerifierCache {
        private val stored = MemoryCodeVerifierCache()
        val entered = Channel<Unit>(Channel.UNLIMITED)
        val release = Channel<Unit>(Channel.UNLIMITED)

        override suspend fun saveCodeVerifier(codeVerifier: String) {
            entered.send(Unit)
            release.receive()
            stored.saveCodeVerifier(codeVerifier)
        }

        override suspend fun loadCodeVerifier(): String? = stored.loadCodeVerifier()

        override suspend fun deleteCodeVerifier() = stored.deleteCodeVerifier()
    }

    private suspend fun <T> realTime(block: suspend () -> T): T =
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { block() } }

    private fun sessionJson(id: UUID) =
        """{"access_token":"access","refresh_token":"refresh","expires_in":3600,"token_type":"bearer",""" +
            """"user":{"id":"$id","aud":"authenticated","email":"anna@example.com"}}"""
}
