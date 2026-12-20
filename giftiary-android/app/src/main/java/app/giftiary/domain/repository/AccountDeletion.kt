package app.giftiary.domain.repository

import kotlinx.coroutines.flow.StateFlow

/**
 * Deleting the signed-in account: on the server first, then everything of it on this device.
 *
 * Once the deletion may have reached the server, it is settled even if the app stops in between:
 * the account stays closed, and the next start asks the server again before any account opens. Only
 * the server's answer decides whether the account is removed from this device or opens again.
 */
interface AccountDeletion {

    val state: StateFlow<AccountDeletionState>

    /**
     * Deletes the signed-in account. Returns once the request is done; [state] then shows what
     * follows, also when the answer was lost and the outcome is still being learned. Calls made
     * while one runs wait for that one.
     *
     * @throws AccountDeletionException if the server refused it: nothing was deleted, and nothing
     * changed locally.
     */
    suspend fun deleteAccount()

    /** Tries again to settle a deletion that [AccountDeletionState.FinishFailed]. */
    fun retry()

    /**
     * For a deletion the server cannot tell about ([AccountDeletionFailure.UNVERIFIABLE]): signs
     * the account out of this device, so that the user can sign in to it again. A new sign-in
     * shows the account still exists, and it opens again with its data; nothing is deleted by
     * this, here or on the server.
     */
    fun signInAgain()

    /** The [AccountDeletionState.Deleted] or [AccountDeletionState.NotDeleted] message was shown. */
    fun onResultShown()
}

sealed interface AccountDeletionState {
    data object Idle : AccountDeletionState

    /** The deletion is being settled or the account removed from this device; it stays closed meanwhile. */
    data object Finishing : AccountDeletionState

    /** Settling could not complete yet; the account stays closed until it does. */
    data class FinishFailed(val failure: AccountDeletionFailure) : AccountDeletionState

    /**
     * Signed out for [AccountDeletion.signInAgain]: the sign-in screens show, the account stays
     * closed and its data here until it is signed in to again. Other accounts open as usual.
     */
    data object AwaitingSignIn : AccountDeletionState

    /** Done and signed out; shown once. */
    data object Deleted : AccountDeletionState

    /** The server still has the account: the deletion did not happen, and its data stays. Shown once. */
    data object NotDeleted : AccountDeletionState
}

enum class AccountDeletionFailure {
    NETWORK,
    SERVER,

    /** Whether the server deleted the account is not known yet. */
    UNCONFIRMED,

    /**
     * The server has no record to tell whether the account was deleted (the request expired, or an
     * older version of the app started the deletion). Only signing in again can show it was not.
     */
    UNVERIFIABLE,
}

class AccountDeletionException(val failure: AccountDeletionFailure) : Exception(failure.name)
