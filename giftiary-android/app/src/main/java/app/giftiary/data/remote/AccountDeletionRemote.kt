package app.giftiary.data.remote

import io.github.jan.supabase.postgrest.postgrest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import javax.inject.Inject

/**
 * The server side of deleting an account, by a request the device names with a secret only it
 * knows. The server keeps the request's outcome, so the device can learn it later, also without a
 * session.
 */
interface AccountDeletionRemote {

    /**
     * Registers a deletion request for [owner] by [requestHash] (lower-case hex SHA-256 of the
     * secret), as [owner] itself. Deletes nothing.
     *
     * @throws RemoteException
     */
    suspend fun prepare(owner: UUID, requestHash: String)

    /**
     * Deletes [owner]'s account and all its data on the server, as [owner] itself, if [secret]
     * names a pending request of the account. Its photos and avatar are queued in the same
     * transaction and removed from Storage by the server afterwards.
     *
     * @throws RemoteException; no failure says whether the account was deleted: ask [outcome].
     */
    suspend fun delete(owner: UUID, secret: String)

    /**
     * What became of the request named by [secret]. Asked with no account at all, so it works once
     * the account's session is gone. A pending request is settled by the question: after
     * [Outcome.NOT_DELETED] it can never delete the account any more.
     *
     * @throws RemoteException for anything but one of the three answers.
     */
    suspend fun outcome(secret: String): Outcome

    enum class Outcome {
        DELETED,
        NOT_DELETED,

        /** The server has no such request: proof of nothing. */
        UNKNOWN,
    }
}

class SupabaseAccountDeletionRemote @Inject constructor(
    private val clients: AccountBoundClients,
    private val accounts: RemoteAccounts,
) : AccountDeletionRemote {

    override suspend fun prepare(owner: UUID, requestHash: String) {
        clients.call(accounts.capture(owner)) { client ->
            client.postgrest.rpc("prepare_account_deletion", buildJsonObject { put("p_request_hash", requestHash) })
        }
    }

    // Always naming the request: its outcome is what tells a lost answer apart from a refusal.
    override suspend fun delete(owner: UUID, secret: String) {
        clients.call(accounts.capture(owner)) { client ->
            client.postgrest.rpc("delete_my_account", buildJsonObject { put("p_request", secret) })
        }
    }

    override suspend fun outcome(secret: String): AccountDeletionRemote.Outcome {
        val body = clients.callWithoutAccount { client ->
            client.postgrest.rpc("account_deletion_outcome", buildJsonObject { put("p_request", secret) }).data
        }
        // "deleted" lets the device delete the account's data, so only an exact JSON string is read
        // as an answer; anything else is a server failure.
        val answer = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonPrimitive
        return when (answer?.takeIf { it.isString }?.content) {
            "deleted" -> AccountDeletionRemote.Outcome.DELETED
            "not_deleted" -> AccountDeletionRemote.Outcome.NOT_DELETED
            "unknown" -> AccountDeletionRemote.Outcome.UNKNOWN
            else -> throw RemoteException(RemoteFailure.SERVER)
        }
    }
}
