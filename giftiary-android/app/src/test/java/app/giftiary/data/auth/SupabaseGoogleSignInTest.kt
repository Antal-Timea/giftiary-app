package app.giftiary.data.auth

import app.giftiary.domain.repository.AuthError
import app.giftiary.domain.repository.AuthException
import app.giftiary.testing.AwaitableCodeVerifierCache
import app.giftiary.testing.FakeGoogleIdTokens
import app.giftiary.testing.noProviderPages
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.FlowType
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.createSupabaseClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.UUID

/** A Google ID token exchanged for a session through the real supabase-kt [Auth] against a fake Auth server. */
@OptIn(SupabaseInternal::class)
@RunWith(RobolectricTestRunner::class)
class SupabaseGoogleSignInTest {

    private val userId = UUID.randomUUID()
    private val requests = mutableListOf<HttpRequestData>()
    private var answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { respondJson(sessionJson()) }
    private val engine = MockEngine { request ->
        requests += request
        answer(request)
    }

    private val verifiers = AwaitableCodeVerifierCache()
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
    private val googleIdTokens = FakeGoogleIdTokens()
    private val repository = SupabaseAuthRepository(auth, noProviderPages(), googleIdTokens)

    @After
    fun tearDown() {
        engine.close()
    }

    @Test
    fun `the ID token and the raw nonce are exchanged for a saved session`() = runTest {
        repository.signInWithGoogle("google-id-token", "raw-nonce")

        val request = requests.single()
        assertTrue(request.url.encodedPath.endsWith("/auth/v1/token"))
        assertEquals("id_token", request.url.parameters["grant_type"])
        val body = body(request)
        assertEquals("google-id-token", body["id_token"]?.jsonPrimitive?.content)
        assertEquals("google", body["provider"]?.jsonPrimitive?.content)
        assertEquals("raw-nonce", body["nonce"]?.jsonPrimitive?.content)
        assertEquals(userId.toString(), auth.currentSessionOrNull()?.user?.id)
        assertNotNull("saved like any session", auth.sessionManager.loadSessionOrNull())
    }

    @Test
    fun `a token Supabase refuses is an error, and no session is left`() = runTest {
        answer = { respondError("bad_jwt", HttpStatusCode.BadRequest) }

        val failure = runCatching { repository.signInWithGoogle("google-id-token", "raw-nonce") }.exceptionOrNull()

        assertTrue("$failure", failure is AuthException)
        assertNull(auth.currentSessionOrNull())
        assertKeepsSecretsOut(failure!!)
    }

    @Test
    fun `a token that cannot be sent is a network failure`() = runTest {
        answer = { throw IOException("offline") }

        val failure = runCatching { repository.signInWithGoogle("google-id-token", "raw-nonce") }.exceptionOrNull()

        assertEquals(AuthError.NETWORK_UNAVAILABLE, (failure as AuthException).error)
        assertKeepsSecretsOut(failure)
    }

    @Test
    fun `a token is not used once someone is signed in, and nothing is sent`() = runTest {
        repository.signInWithGoogle("google-id-token", "raw-nonce")
        val sessionBefore = auth.currentSessionOrNull()

        val failure = runCatching { repository.signInWithGoogle("another-token", "another-nonce") }.exceptionOrNull()

        assertEquals(AuthError.SIGNED_IN_ALREADY, (failure as AuthException).error)
        assertEquals(1, requests.size)
        assertEquals(sessionBefore, auth.currentSessionOrNull())
    }

    @Test
    fun `a recovery link opened while the Google token is exchanged waits, then leaves Google's session alone`() = runTest {
        val google = CompletableDeferred<Unit>()
        answer = { google.await(); respondJson(sessionJson()) }
        val signingIn = async(Dispatchers.Default) { repository.signInWithGoogle("google-id-token", "raw-nonce") }
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (requests.isEmpty()) delay(10) } }

        val recovering = async(Dispatchers.Default) { runCatching { repository.exchangeRecoveryCode("recovery-code") } }
        google.complete(Unit)
        signingIn.await()

        val failure = recovering.await().exceptionOrNull()
        assertEquals(AuthError.SIGNED_IN_ALREADY, (failure as AuthException).error)
        assertEquals("the recovery code never reached the server", 1, requests.size)
        assertEquals(userId.toString(), auth.currentSessionOrNull()?.user?.id)
    }

    @Test
    fun `a late confirmation or provider callback leaves the Google session alone`() = runTest {
        repository.signInWithGoogle("google-id-token", "raw-nonce")

        val failure = runCatching { repository.completeSignIn("late-callback-code") }.exceptionOrNull()

        assertEquals(AuthError.SIGNED_IN_ALREADY, (failure as AuthException).error)
        assertEquals("the code never reached the server", 1, requests.size)
        assertEquals(userId.toString(), auth.currentSessionOrNull()?.user?.id)
    }

    @Test
    fun `a callback that arrives while the Google token is exchanged waits, then leaves Google's session alone`() = runTest {
        val google = CompletableDeferred<Unit>()
        answer = { google.await(); respondJson(sessionJson()) }
        val signingIn = async(Dispatchers.Default) { repository.signInWithGoogle("google-id-token", "raw-nonce") }
        withContext(Dispatchers.Default) { withTimeout(5_000) { while (requests.isEmpty()) delay(10) } }

        val completing = async(Dispatchers.Default) { runCatching { repository.completeSignIn("callback-code") } }
        google.complete(Unit)
        signingIn.await()

        assertEquals(AuthError.SIGNED_IN_ALREADY, (completing.await().exceptionOrNull() as AuthException).error)
        assertEquals(1, requests.size)
        assertEquals(userId.toString(), auth.currentSessionOrNull()?.user?.id)
    }

    @Test
    fun `a Google token that arrives during a recovery is not used, so the new password stays with the recovered account`() = runTest {
        val recovered = UUID.randomUUID()
        answer = { respondJson("{}") }
        verifiers.savedBy { repository.requestPasswordReset("anna@example.com") }
        answer = { respondJson(sessionJson(recovered)) }
        repository.exchangeRecoveryCode("recovery-code")

        val failure = runCatching { repository.signInWithGoogle("google-id-token", "raw-nonce") }.exceptionOrNull()

        assertEquals(AuthError.SIGNED_IN_ALREADY, (failure as AuthException).error)
        assertTrue(requests.none { it.url.parameters["grant_type"] == "id_token" })
        assertEquals(recovered.toString(), auth.currentSessionOrNull()?.user?.id)
    }

    @Test
    fun `signing out, online or offline, also clears the credential state`() = runTest {
        repository.signInWithGoogle("google-id-token", "raw-nonce")
        answer = { respond("", HttpStatusCode.NoContent) }
        repository.signOut()
        assertEquals(1, googleIdTokens.clearStateCalls)

        answer = { respondJson(sessionJson()) }
        repository.signInWithGoogle("google-id-token", "raw-nonce")
        answer = { throw IOException("offline") }
        repository.signOut()
        assertEquals(2, googleIdTokens.clearStateCalls)
        assertNull(auth.currentSessionOrNull())

        repository.clearLocalSession()
        assertEquals(3, googleIdTokens.clearStateCalls)
    }

    private fun sessionJson(id: UUID = userId) =
        """{"access_token":"access","refresh_token":"refresh","expires_in":3600,"token_type":"bearer",""" +
            """"user":{"id":"$id","aud":"authenticated","email":"anna@example.com"}}"""

    // Nothing that may end up in a log or a crash report, causes included, carries the token or the nonce.
    private fun assertKeepsSecretsOut(failure: Throwable) {
        val text = failure.stackTraceToString()
        assertFalse(text, "google-id-token" in text)
        assertFalse(text, "raw-nonce" in text)
    }

    private fun body(request: HttpRequestData) =
        Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject

    private fun MockRequestHandleScope.respondJson(body: String) = respond(body, HttpStatusCode.OK, JSON_HEADERS)

    private fun MockRequestHandleScope.respondError(code: String, status: HttpStatusCode) =
        respond("""{"code":${status.value},"error_code":"$code","msg":"refused"}""", status, JSON_HEADERS)

    private companion object {
        val JSON_HEADERS = headersOf(HttpHeaders.ContentType, "application/json")
    }
}
