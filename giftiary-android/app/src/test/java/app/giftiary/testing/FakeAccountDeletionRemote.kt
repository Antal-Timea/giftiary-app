package app.giftiary.testing

import app.giftiary.data.remote.AccountDeletionRemote
import app.giftiary.data.remote.AccountDeletionRemote.Outcome
import app.giftiary.data.remote.RemoteException
import app.giftiary.data.remote.RemoteFailure
import app.giftiary.data.user.DeviceProofs
import kotlinx.coroutines.CompletableDeferred
import java.util.Collections
import java.util.UUID

/**
 * The server's deletion requests, by the hash of their secret: prepared requests are pending until
 * a deletion with them commits, or a question about them settles them as not deleted.
 */
class FakeAccountDeletionRemote : AccountDeletionRemote {

    enum class Request { PENDING, DELETED, NOT_DELETED }

    private val requests: MutableMap<String, Pair<UUID, Request>> = Collections.synchronizedMap(mutableMapOf())

    /** Every call by name, in order: "prepare", "delete" or "outcome". */
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val prepared: MutableList<Pair<UUID, String>> = Collections.synchronizedList(mutableListOf())
    val deletions: MutableList<Pair<UUID, String>> = Collections.synchronizedList(mutableListOf())
    val questions: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val deletedAccounts: MutableSet<UUID> = Collections.synchronizedSet(mutableSetOf())

    /** Thrown as a [RemoteException] by every call of that kind while set; nothing is registered. */
    var prepareFailure: RemoteFailure? = null
    var outcomeFailure: RemoteFailure? = null

    /** Thrown by every deletion while set; after the deletion committed if [deleteCommitsAnyway]. */
    var deleteFailure: RemoteFailure? = null
    var deleteCommitsAnyway = false

    /** When set, each deletion waits for it, to observe what happens meanwhile. */
    var gate: CompletableDeferred<Unit>? = null

    /** Runs as each call reaches the server, e.g. to see what had happened by then. */
    var onCall: (String) -> Unit = {}

    fun request(secret: String): Request? = requests[DeviceProofs.hashOf(secret)]?.second

    /** As the server does after seven days, or once the account was deleted another way. */
    fun forget(secret: String) {
        requests.remove(DeviceProofs.hashOf(secret))
    }

    override suspend fun prepare(owner: UUID, requestHash: String) {
        calls += "prepare"
        onCall("prepare")
        prepareFailure?.let { throw RemoteException(it) }
        prepared += owner to requestHash
        requests.putIfAbsent(requestHash, owner to Request.PENDING)
    }

    override suspend fun delete(owner: UUID, secret: String) {
        calls += "delete"
        deletions += owner to secret
        onCall("delete")
        gate?.await()
        deleteFailure?.takeUnless { deleteCommitsAnyway }?.let { throw RemoteException(it) }
        val hash = DeviceProofs.hashOf(secret)
        synchronized(requests) {
            val request = requests[hash]
            when {
                request == null || request.first != owner || request.second == Request.NOT_DELETED ->
                    throw RemoteException(RemoteFailure.SERVER)
                request.second == Request.PENDING -> {
                    requests[hash] = owner to Request.DELETED
                    deletedAccounts += owner
                }
            }
        }
        deleteFailure?.let { throw RemoteException(it) }
    }

    override suspend fun outcome(secret: String): Outcome {
        calls += "outcome"
        questions += secret
        onCall("outcome")
        outcomeFailure?.let { throw RemoteException(it) }
        val hash = DeviceProofs.hashOf(secret)
        return synchronized(requests) {
            val request = requests[hash] ?: return Outcome.UNKNOWN
            when (request.second) {
                Request.DELETED -> Outcome.DELETED
                Request.NOT_DELETED -> Outcome.NOT_DELETED
                Request.PENDING -> {
                    requests[hash] = request.first to Request.NOT_DELETED
                    Outcome.NOT_DELETED
                }
            }
        }
    }
}
