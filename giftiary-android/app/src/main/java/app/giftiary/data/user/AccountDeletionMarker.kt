package app.giftiary.data.user

import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject

/**
 * The account whose deletion was started and has not been finished on this device, with the
 * secret naming its deletion request on the server. Written before any request and cleared only
 * once the device is clean (or the server refused, or said the request can no longer delete the
 * account), so a process that dies in between still knows on its next start. Excluded from backups:
 * the secret lets anyone ask about the request.
 *
 * Each write returns whether it reached the disk. A failed write still changes what this process
 * reads, as SharedPreferences keeps it in memory, but not what the next process will.
 */
class AccountDeletionMarker internal constructor(private val preferences: SharedPreferences) {

    @Inject
    constructor(@ApplicationContext context: Context) :
        this(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE))

    fun owner(): UUID? = preferences.getString(OWNER, null)?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    /** Null for a deletion an older version of the app started, before requests had secrets. */
    fun secret(): String? = preferences.getString(SECRET, null)

    /** Whether the deletion itself may have been sent; until then nothing can have been deleted. */
    fun isSent(): Boolean = preferences.getBoolean(SENT, false)

    /**
     * Whether the server confirmed the deletion. Kept because the confirmation cannot always be had
     * again once the account is removed from this device.
     */
    fun isConfirmed(): Boolean = preferences.getBoolean(CONFIRMED, false)

    /**
     * Whether the account's session was removed from this device so that the user can sign in
     * again: any session of the account from then on is a new sign-in.
     */
    fun isAwaitingSignIn(): Boolean = preferences.getBoolean(AWAITING_SIGN_IN, false)

    fun set(owner: UUID, secret: String): Boolean = write {
        putString(OWNER, owner.toString())
        putString(SECRET, secret)
        remove(SENT)
        remove(CONFIRMED)
        remove(AWAITING_SIGN_IN)
    }

    fun markSent(): Boolean = write { putBoolean(SENT, true) }

    fun confirm(): Boolean = write { putBoolean(CONFIRMED, true) }

    fun markAwaitingSignIn(): Boolean = write { putBoolean(AWAITING_SIGN_IN, true) }

    fun clear(): Boolean = write {
        remove(OWNER)
        remove(SECRET)
        remove(SENT)
        remove(CONFIRMED)
        remove(AWAITING_SIGN_IN)
    }

    // Synchronous, and its result kept: a request may only leave once its marker is on disk.
    private inline fun write(change: SharedPreferences.Editor.() -> Unit): Boolean =
        preferences.edit().apply(change).commit()

    private companion object {
        const val PREFERENCES_NAME = "giftiary_account_deletion"
        const val OWNER = "owner"
        const val SECRET = "secret"
        const val SENT = "sent"
        const val CONFIRMED = "confirmed"
        const val AWAITING_SIGN_IN = "awaiting_sign_in"
    }
}
