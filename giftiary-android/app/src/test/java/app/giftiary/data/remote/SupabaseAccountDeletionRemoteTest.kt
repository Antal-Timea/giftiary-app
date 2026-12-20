package app.giftiary.data.remote

import app.giftiary.data.remote.AccountDeletionRemote.Outcome
import app.giftiary.data.remote.RemoteTestData.alice
import app.giftiary.data.remote.RemoteTestData.bob
import app.giftiary.data.remote.RemoteTestData.token
import app.giftiary.data.user.DeviceProofs
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionSource
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

/** The deletion RPCs against a fake PostgREST: what is sent, and how refusals and lost answers are read. */
@OptIn(SupabaseInternal::class)
@RunWith(RobolectricTestRunner::class)
class SupabaseAccountDeletionRemoteTest {

    private val requests = mutableListOf<HttpRequestData>()
    private var answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { respond("", HttpStatusCode.NoContent) }
    private val engine = MockEngine { request ->
        requests += request
        answer(request)
    }

    private val auth: Auth = createSupabaseClient(URL, PUBLISHABLE_KEY) {
        install(Auth) {
            sessionManager = MemorySessionManager()
            codeVerifierCache = MemoryCodeVerifierCache()
            autoLoadFromStorage = false
            autoSetupPlatform = false
            alwaysAutoRefresh = false
        }
    }.auth
    private val clients = AccountBoundClients(URL, PUBLISHABLE_KEY, engine)
    private val remote = SupabaseAccountDeletionRemote(clients, RemoteAccounts(auth))

    @Before
    fun signIn() = runTest {
        auth.importSession(
            UserSession(token(alice), "refresh", expiresIn = 3600, tokenType = "bearer", user = UserInfo(aud = "authenticated", id = alice.toString())),
            autoRefresh = false,
            source = SessionSource.Storage,
        )
    }

    @After
    fun tearDown() {
        engine.close()
    }

    @Test
    fun `a request is prepared as the account itself, by the secret's hash only`() = runTest {
        remote.prepare(alice, HASH)

        val request = requests.single()
        assertEquals("POST /rest/v1/rpc/prepare_account_deletion", "${request.method.value} ${request.url.encodedPath}")
        assertEquals(Json.parseToJsonElement("""{"p_request_hash":"$HASH"}"""), bodyOf(request))
        assertEquals("Bearer ${token(alice)}", request.headers[HttpHeaders.Authorization])
    }

    @Test
    fun `the account is deleted by its own token, naming the request and nobody`() = runTest {
        remote.delete(alice, SECRET)

        val request = requests.single()
        assertEquals("POST /rest/v1/rpc/delete_my_account", "${request.method.value} ${request.url.encodedPath}")
        assertEquals(Json.parseToJsonElement("""{"p_request":"$SECRET"}"""), bodyOf(request))
        assertEquals("Bearer ${token(alice)}", request.headers[HttpHeaders.Authorization])
    }

    @Test
    fun `nothing is sent for an account the session does not belong to`() = runTest {
        assertFailure(RemoteFailure.ACCOUNT_MISMATCH) { remote.prepare(bob, HASH) }
        assertFailure(RemoteFailure.ACCOUNT_MISMATCH) { remote.delete(bob, SECRET) }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `refusals and lost answers are told apart`() = runTest {
        for (call in listOf<suspend () -> Unit>({ remote.prepare(alice, HASH) }, { remote.delete(alice, SECRET) })) {
            answer = { respondError("42501", HttpStatusCode.Forbidden) }
            assertFailure(RemoteFailure.FORBIDDEN) { call() }

            answer = { respond("""{"message":"JWT expired"}""", HttpStatusCode.Unauthorized, JSON_HEADERS) }
            assertFailure(RemoteFailure.UNAUTHENTICATED) { call() }

            answer = { respondError("XX000", HttpStatusCode.InternalServerError) }
            assertFailure(RemoteFailure.SERVER) { call() }

            answer = { throw IOException("offline") }
            assertFailure(RemoteFailure.NETWORK) { call() }
        }
    }

    @Test
    fun `the outcome is asked without any account's token, even while one is signed in`() = runTest {
        answer = { respond("\"deleted\"", HttpStatusCode.OK, JSON_HEADERS) }

        assertEquals(Outcome.DELETED, remote.outcome(SECRET))

        val request = requests.single()
        assertEquals("POST /rest/v1/rpc/account_deletion_outcome", "${request.method.value} ${request.url.encodedPath}")
        assertEquals(Json.parseToJsonElement("""{"p_request":"$SECRET"}"""), bodyOf(request))
        assertFalse(request.headers[HttpHeaders.Authorization].orEmpty().contains(token(alice)))
        assertEquals(PUBLISHABLE_KEY, request.headers["apikey"])
    }

    @Test
    fun `the outcome is asked with no session at all`() = runTest {
        auth.clearSession()
        answer = { respond("\"not_deleted\"", HttpStatusCode.OK, JSON_HEADERS) }

        assertEquals(Outcome.NOT_DELETED, remote.outcome(SECRET))
        assertFalse(requests.single().headers[HttpHeaders.Authorization].orEmpty().contains(token(alice)))
    }

    @Test
    fun `each of the three answers is read, and only them`() = runTest {
        val answers = mapOf("\"deleted\"" to Outcome.DELETED, " \"not_deleted\"\n" to Outcome.NOT_DELETED, "\"unknown\"" to Outcome.UNKNOWN)
        for ((body, outcome) in answers) {
            answer = { respond(body, HttpStatusCode.OK, JSON_HEADERS) }
            assertEquals(outcome, remote.outcome(SECRET))
        }
        val unexpected = listOf(
            "", "null", "deleted", "\"Deleted\"", "\"DELETED\"", "\"deleted \"", "[\"deleted\"]",
            "{\"account_deletion_outcome\":\"deleted\"}", "true", "\"\"", "\"pending\"",
        )
        for (body in unexpected) {
            answer = { respond(body, HttpStatusCode.OK, JSON_HEADERS) }
            assertFailure(RemoteFailure.SERVER) { remote.outcome(SECRET) }
        }
    }

    @Test
    fun `refusals, server errors and lost answers to the question are failures, never an outcome`() = runTest {
        answer = { respondError("XX000", HttpStatusCode.InternalServerError) }
        assertFailure(RemoteFailure.SERVER) { remote.outcome(SECRET) }
        // The function not deployed yet, as on a backend without the migration.
        answer = { respondError("PGRST202", HttpStatusCode.NotFound) }
        assertFailure(RemoteFailure.SERVER) { remote.outcome(SECRET) }
        answer = { respondError("22023", HttpStatusCode.BadRequest) }
        assertFailure(RemoteFailure.CONSTRAINT_VIOLATION) { remote.outcome(SECRET) }
        answer = { throw IOException("offline") }
        assertFailure(RemoteFailure.NETWORK) { remote.outcome(SECRET) }
    }

    private suspend fun assertFailure(expected: RemoteFailure, block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue("expected $expected but got $failure", failure is RemoteException)
        assertEquals(expected, (failure as RemoteException).failure)
    }

    private fun bodyOf(request: HttpRequestData) =
        Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())

    private fun MockRequestHandleScope.respondError(code: String, status: HttpStatusCode) =
        respond("""{"code":"$code","message":"refused","details":null,"hint":null}""", status, JSON_HEADERS)

    private companion object {
        const val URL = "https://test.supabase.co"
        const val PUBLISHABLE_KEY = "sb_publishable_test-key"
        val SECRET = "ab".repeat(32)
        val HASH = DeviceProofs.hashOf(SECRET)
        val JSON_HEADERS = headersOf(HttpHeaders.ContentType, "application/json")
    }
}
