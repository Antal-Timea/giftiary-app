package app.giftiary.testing

import io.github.jan.supabase.auth.CodeVerifierCache
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * A PKCE verifier cache a test can wait on. supabase-kt saves a new verifier in a coroutine of its
 * own and returns before it is stored, so a test that exchanges a code at once may find none. An
 * app user is far slower than that, but the same asynchronous save sits behind them too.
 */
class AwaitableCodeVerifierCache(
    private val delegate: CodeVerifierCache = MemoryCodeVerifierCache(),
) : CodeVerifierCache {

    // Counted only once a save has finished, so a failed or cancelled one never lets a test through.
    private val completedSaves = MutableStateFlow(0)

    override suspend fun saveCodeVerifier(codeVerifier: String) {
        delegate.saveCodeVerifier(codeVerifier)
        completedSaves.update { it + 1 }
    }

    override suspend fun loadCodeVerifier(): String? = delegate.loadCodeVerifier()

    override suspend fun deleteCodeVerifier() = delegate.deleteCodeVerifier()

    /**
     * Runs [request], then waits until one more save has completed than had before it started.
     *
     * This identifies the request's own save only when requests in one fixture run one after
     * another: no earlier save still outstanding and no unrelated save meanwhile. A completion count
     * cannot tell overlapping requests apart.
     */
    suspend fun <T> savedBy(timeout: Duration = 5.seconds, request: suspend () -> T): T {
        val before = completedSaves.value
        val result = request()
        // Real time: the save runs on the SDK's own dispatcher, which a test scheduler does not drive.
        withContext(Dispatchers.Default) {
            withTimeout(timeout) { completedSaves.first { it > before } }
        }
        return result
    }
}
