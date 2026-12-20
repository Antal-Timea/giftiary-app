package app.giftiary.data.remote

import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.status.SessionStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import javax.inject.Inject
import kotlin.time.Duration

/** Captures the signed-in account for remote work; see [RemoteAccount]. */
class RemoteAccounts @Inject constructor(
    private val auth: Auth,
) {

    /**
     * The current session's token, bound to [ownerUserId]. It is not refreshed here: a refresh
     * happens on the global session, which by then may belong to another account.
     *
     * @throws RemoteException see [RemoteAccount.capture]
     */
    fun capture(ownerUserId: UUID): RemoteAccount =
        RemoteAccount.capture(ownerUserId, auth.currentSessionOrNull()?.accessToken)

    /**
     * Waits up to [timeout] for the session to hold an access token other than [replacing]'s, e.g.
     * once the SDK has refreshed a token that expired while the device was offline. Only waits:
     * the refresh stays the SDK's own. Whether the new token is the same account's is for
     * [capture] to check.
     */
    suspend fun awaitNewToken(replacing: RemoteAccount?, timeout: Duration): Boolean =
        withTimeoutOrNull(timeout) {
            auth.sessionStatus.first { status ->
                val token = (status as? SessionStatus.Authenticated)?.session?.accessToken
                token != null && token != replacing?.accessToken
            }
        } != null

    /**
     * Returns once [capture] would succeed for [ownerUserId], at once if it already would, checked
     * again whenever the session changes. It starts from the session as it is when called, so,
     * unlike [sessionUsable], it cannot miss a restore that happened just before. Only waits, with
     * no time limit: it may never return if the session never becomes usable for the account.
     */
    suspend fun awaitUsable(ownerUserId: UUID) {
        auth.sessionStatus.first { capturable(ownerUserId) }
    }

    // The very check capture makes, so a wait never ends where capture would still refuse. Only its
    // refusal means "not yet"; anything else is a bug and is not hidden.
    private fun capturable(ownerUserId: UUID): Boolean = try {
        capture(ownerUserId)
        true
    } catch (e: RemoteException) {
        false
    }

    /**
     * Emits as the collector sees the session hold an access token after holding none, or a
     * different one than just before (including the current one on collection): the moments work
     * refused for want of a usable session may succeed, e.g. when the SDK restores the same token
     * on returning to the foreground, or after a refresh. Losing the session emits nothing, and the
     * token itself never leaves this class. Whose token it is, is for [capture] to check.
     *
     * The session is state, not events: a collector that is not scheduled while the session is
     * briefly gone never sees it gone, so this may miss a restore of the same token.
     */
    val sessionUsable: Flow<Unit>
        get() = auth.sessionStatus
            .map { (it as? SessionStatus.Authenticated)?.session?.accessToken }
            // Before dropping the nulls, so the same token after none counts again.
            .distinctUntilChanged()
            .filterNotNull()
            .map { }
}
