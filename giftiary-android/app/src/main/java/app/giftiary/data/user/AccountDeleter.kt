package app.giftiary.data.user

import android.util.Log
import app.giftiary.data.remote.AccountDeletionRemote
import app.giftiary.data.remote.AccountDeletionRemote.Outcome
import app.giftiary.data.remote.RemoteException
import app.giftiary.di.ApplicationScope
import app.giftiary.domain.model.AuthState
import app.giftiary.domain.repository.AccountDeletion
import app.giftiary.domain.repository.AccountDeletionException
import app.giftiary.domain.repository.AccountDeletionFailure
import app.giftiary.domain.repository.AccountDeletionState
import app.giftiary.domain.repository.AuthRepository
import app.giftiary.domain.repository.OwnerSessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Deletes the signed-in account: the server first, while its session still works, then this
 * device. The deletion goes by a request whose secret [AccountDeletionMarker] holds from before the
 * first request until the device is clean, so a deletion the server may have done is always
 * settled, by the next start if the app stops in between.
 *
 * Only the server's word about that request settles it: the deletion succeeding, or the request's
 * outcome. Neither losing the session nor a device proof is taken as an answer. Until then the
 * account stays closed and its data stays here. "Not deleted" opens the account again; "deleted"
 * lets [LocalAccountPurge] remove it from the device. A request the server has no record of can
 * only be settled by the user signing in to the account again ([signInAgain]), which opens it.
 */
@Singleton
class AccountDeleter @Inject constructor(
    private val ownerSession: OwnerSession,
    private val authRepository: AuthRepository,
    private val remote: AccountDeletionRemote,
    private val marker: AccountDeletionMarker,
    private val localPurge: LocalAccountPurge,
    @ApplicationScope private val scope: CoroutineScope,
) : AccountDeletion {

    private val _state = MutableStateFlow<AccountDeletionState>(
        if (marker.owner() != null) AccountDeletionState.Finishing else AccountDeletionState.Idle,
    )
    override val state: StateFlow<AccountDeletionState> = _state.asStateFlow()

    // One deletion step at a time, whether started by the user, a retry or the auth state.
    private val mutex = Mutex()
    private var running: Deferred<Unit>? = null
    private var started = false

    /**
     * Called once from the Application; later calls do nothing. Settles a deletion an earlier
     * process left unsettled.
     */
    fun start() {
        synchronized(this) {
            if (started) return
            started = true
        }
        marker.owner()?.let { settleWhenPossible(it, authRepository.authState) }
    }

    override suspend fun deleteAccount() {
        // In the application's scope: the outcome must not depend on the screen that asked staying.
        val deletion = synchronized(this) {
            running?.takeIf { it.isActive } ?: scope.async { deleteSignedInAccount() }.also { running = it }
        }
        deletion.await()
    }

    override fun retry() {
        val owner = marker.owner() ?: return
        if (_state.value !is AccountDeletionState.FinishFailed) return
        scope.launch { settle(owner) }
    }

    override fun signInAgain() {
        val owner = marker.owner() ?: return
        if (_state.value != AccountDeletionState.FinishFailed(AccountDeletionFailure.UNVERIFIABLE)) return
        scope.launch {
            mutex.withLock {
                if (marker.owner() != owner || marker.isConfirmed()) return@launch
                try {
                    authRepository.clearLocalSession()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Signing out for a new sign-in failed: ${e::class.simpleName}")
                    return@launch
                }
                // Only once the old session is seen gone, refresh token and all, is any later
                // session of the account one the user signed in to anew.
                val auth = authRepository.authState.first { it != AuthState.Restoring }
                if (auth is AuthState.SignedIn && auth.user.id == owner) return@launch
                // A failed write is still true for this process; the next one, without it, offers
                // signing in again.
                marker.markAwaitingSignIn()
                _state.value = AccountDeletionState.AwaitingSignIn
            }
            settleWhenPossible(owner, authRepository.authState)
        }
    }

    override fun onResultShown() {
        _state.update {
            if (it == AccountDeletionState.Deleted || it == AccountDeletionState.NotDeleted) AccountDeletionState.Idle else it
        }
    }

    private suspend fun deleteSignedInAccount(): Unit = mutex.withLock {
        val owner = (ownerSession.state.value as? OwnerSessionState.Ready)?.user?.id
            ?: throw AccountDeletionException(AccountDeletionFailure.SERVER)
        // One deletion at a time on this device: another account's, still unsettled, keeps its marker.
        if (marker.owner() != null) throw AccountDeletionException(AccountDeletionFailure.SERVER)
        val secret = DeviceProofs.newSecret()
        // Nothing is sent unless the next process would know about it. A failed write still shows
        // in this process, so it is undone here; on disk there is nothing to undo.
        if (!marker.set(owner, secret)) failUnsent()
        try {
            remote.prepare(owner, DeviceProofs.hashOf(secret))
        } catch (e: Exception) {
            // The deletion itself was never sent, so nothing was deleted, whatever the answer was.
            marker.clear()
            if (e is CancellationException) throw e
            throw AccountDeletionException(AccountDeletionFailure.SERVER)
        }
        // A prepared request deletes nothing by itself; on disk it reads as never sent.
        if (!marker.markSent()) failUnsent()
        val deleted = try {
            remote.delete(owner, secret)
            true
        } catch (e: CancellationException) {
            // The request may have reached the server: the marker stays, and the next start settles it.
            throw e
        } catch (e: Exception) {
            // No failure says what happened, not even a refusal: an earlier attempt of the same
            // request may have committed meanwhile. Only the request's outcome tells.
            Log.w(TAG, "Deleting the account failed: ${(e as? RemoteException)?.failure ?: e::class.simpleName}")
            false
        }
        _state.value = AccountDeletionState.Finishing
        ownerSession.closeDeletedAccount(owner)
        if (!deleted) {
            when (val outcome = outcomeOf(secret)) {
                Outcome.DELETED -> Unit
                Outcome.NOT_DELETED -> {
                    marker.clear()
                    ownerSession.reopenAccount(owner)
                    _state.value = AccountDeletionState.Idle
                    throw AccountDeletionException(AccountDeletionFailure.SERVER)
                }
                Outcome.UNKNOWN, null -> {
                    _state.value = AccountDeletionState.FinishFailed(failureOf(outcome))
                    // Asked once just now: the next attempts wait for a retry or a change of the auth state.
                    settleWhenPossible(owner, authRepository.authState.drop(1))
                    return@withLock
                }
            }
        }
        confirmAndFinish(owner)
        Unit
    }

    private fun failUnsent(): Nothing {
        marker.clear()
        throw AccountDeletionException(AccountDeletionFailure.SERVER)
    }

    /** Settles [owner]'s deletion at each of [authStates] until it is. */
    private fun settleWhenPossible(owner: UUID, authStates: Flow<AuthState>) {
        scope.launch { authStates.first { it != AuthState.Restoring && settle(owner) } }
    }

    /**
     * Learns from the server what became of [owner]'s deletion request, and acts on it. The
     * deletion is never sent again: asking about the request settles it for good.
     *
     * @return whether nothing is left to do.
     */
    private suspend fun settle(owner: UUID): Boolean = mutex.withLock {
        if (marker.owner() != owner) return true
        ownerSession.closeDeletedAccount(owner)
        if (marker.isConfirmed()) return finishLocally(owner)
        if (marker.isAwaitingSignIn()) return settleBySignIn(owner)
        _state.value = AccountDeletionState.Finishing
        val secret = marker.secret()
        val outcome = when {
            // Started by an older version of the app, by a request with no outcome to ask about.
            // Sending that deletion again could delete an account the user has since decided to
            // keep: only signing in again can settle it.
            secret == null -> Outcome.UNKNOWN
            // Stopped before the deletion was sent: there is nothing to ask about.
            !marker.isSent() -> Outcome.NOT_DELETED
            else -> outcomeOf(secret)
        }
        when (outcome) {
            Outcome.DELETED -> confirmAndFinish(owner)
            Outcome.NOT_DELETED -> {
                reopen(owner)
                true
            }
            Outcome.UNKNOWN, null -> {
                _state.value = AccountDeletionState.FinishFailed(failureOf(outcome))
                false
            }
        }
    }

    /**
     * After [signInAgain]: a session of [owner] now is one the user signed in to anew, which only
     * an existing account can have. Nothing is purged this way, whatever happens.
     */
    private suspend fun settleBySignIn(owner: UUID): Boolean {
        val auth = authRepository.authState.first { it != AuthState.Restoring }
        if (auth is AuthState.SignedIn && auth.user.id == owner) {
            reopen(owner)
            return true
        }
        _state.value = AccountDeletionState.AwaitingSignIn
        return false
    }

    // A clear that does not reach the disk leaves the marker for the next start, which comes to the
    // same answer again: the outcome and a new session are both final.
    private fun reopen(owner: UUID) {
        marker.clear()
        ownerSession.reopenAccount(owner)
        _state.value = AccountDeletionState.NotDeleted
    }

    // An unconfirmed write costs only a question: the next start asks the outcome again, which
    // stays "deleted", before the purge it may have missed.
    private suspend fun confirmAndFinish(owner: UUID): Boolean {
        marker.confirm()
        return finishLocally(owner)
    }

    private fun failureOf(outcome: Outcome?) =
        if (outcome == Outcome.UNKNOWN) AccountDeletionFailure.UNVERIFIABLE else AccountDeletionFailure.UNCONFIRMED

    /** The request's outcome; null without an answer, which is as good as [Outcome.UNKNOWN]. */
    private suspend fun outcomeOf(secret: String): Outcome? = try {
        remote.outcome(secret)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RemoteException) {
        Log.w(TAG, "Asking about the account deletion failed: ${e.failure}")
        null
    }

    private suspend fun finishLocally(owner: UUID): Boolean {
        _state.value = AccountDeletionState.Finishing
        try {
            // Another account may have signed in since (only after an earlier process stopped half
            // way); the purge leaves its session, sync and reminders alone.
            localPurge.purge(owner)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Each step can simply run again; the marker keeps the account closed until they all did.
            Log.w(TAG, "Finishing the account deletion failed: ${e::class.simpleName}")
            _state.value = AccountDeletionState.FinishFailed(AccountDeletionFailure.SERVER)
            return false
        }
        // Left on disk by a failed write, the marker only runs this purge once more on the next
        // start, which finds nothing left of the account.
        marker.clear()
        _state.value = AccountDeletionState.Deleted
        return true
    }

    private companion object {
        const val TAG = "AccountDeleter"
    }
}
