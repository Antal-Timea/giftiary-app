package app.giftiary.data.photos

import android.util.Log
import app.giftiary.data.local.dao.GiftDao
import app.giftiary.data.local.dao.GiftIdeaDao
import app.giftiary.data.local.dao.PersonDao
import app.giftiary.data.local.dao.PhotoTransferDao
import app.giftiary.data.local.dao.SyncOperationDao
import app.giftiary.data.local.dao.WishDao
import app.giftiary.data.local.entity.PhotoTransferKind
import app.giftiary.data.local.entity.SyncEntityType
import app.giftiary.data.remote.GiftPhotoRemote
import app.giftiary.data.remote.MISSING_PHOTOS_PAGE
import app.giftiary.data.remote.RemoteAccount
import app.giftiary.data.remote.RemoteException
import app.giftiary.data.remote.RemoteFailure
import app.giftiary.data.remote.RemoteReader
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gift, person and wish photos' part of a sync drain, around the push of the rows. All live in the
 * same bucket and folder, so a row of any of these kinds is a reference to the photo it names.
 *
 * - [recoverMissing] before it: a photo the backend's live rows name but whose object is gone (a
 *   stale reference) is queued for upload again, if a live row here names it and the file is here.
 * - [upload] first: a photo selected on this device goes to Storage before any row naming it is
 *   pushed ([isUploadPending] holds that row back), so the backend never names a missing object.
 * - [deleteUnused] after: a replaced or removed photo's object is deleted only once the row no
 *   longer naming it has been pushed and no row of the backend names it, so other devices never
 *   point at a deleted object either.
 * - [pruneLocal] last: photo files no row and no transfer needs any more leave this device.
 *
 * Every step can simply run again: an upload replaces the same path, deleting a gone object
 * succeeds, and nothing is forgotten until it succeeded.
 */
@Singleton
class GiftPhotoSync @Inject constructor(
    private val transfers: PhotoTransferDao,
    private val gifts: GiftDao,
    private val ideas: GiftIdeaDao,
    private val people: PersonDao,
    private val wishes: WishDao,
    private val operations: SyncOperationDao,
    private val files: GiftPhotoFiles,
    private val remote: GiftPhotoRemote,
    private val reader: RemoteReader,
    private val clock: Clock,
) {

    /** Whether the row's current photo is still on this device only, so the row must wait. */
    suspend fun isUploadPending(owner: UUID, entityType: SyncEntityType, entityId: UUID): Boolean {
        val path = when (entityType) {
            SyncEntityType.GIFT -> gifts.findById(entityId, owner)?.photoPath
            SyncEntityType.GIFT_IDEA -> ideas.findById(entityId, owner)?.photoPath
            SyncEntityType.PERSON -> people.findById(entityId, owner)?.photoPath
            SyncEntityType.WISH -> wishes.findById(entityId, owner)?.photoPath
            else -> null
        } ?: return false
        return transfers.find(path, owner)?.kind == PhotoTransferKind.UPLOAD
    }

    /** Whether any row of [owner] here names a photo: only then can a stale reference concern it. */
    suspend fun namesPhotos(owner: UUID): Boolean = namedPaths(owner).isNotEmpty()

    suspend fun hasPending(owner: UUID, kind: PhotoTransferKind): Boolean = transfers.getAll(owner, kind).isNotEmpty()

    /**
     * Queues the upload of photos whose objects are gone while live rows name them, on the backend
     * and here alike, from the file this device has: the backend's answer alone never brings a photo
     * back, so a photo removed or only named by deleted rows here stays gone, and one already
     * waiting to upload or be deleted is left to that transfer. Uploading replaces the same path, so
     * two devices repairing the same photo do no harm. A photo whose file is not here stays
     * unavailable on this device and is counted as [PhotoRecovery.unrecoverable]. At most
     * [MAX_RECOVERY_PAGES] pages a drain; the rest waits for the next.
     */
    suspend fun recoverMissing(account: RemoteAccount): PhotoRecovery {
        val owner = account.ownerUserId
        var queued = 0
        var unrecoverable = 0
        if (owner in recoveryUnsupported) return PhotoRecovery(0, 0, sessionRefused = false)
        // Each drain goes on where the last one stopped, so a long run of paths this device cannot
        // repair never keeps it from the ones after them.
        var after: String? = recoveryCursors[owner]
        try {
            var pages = 0
            while (true) {
                if (pages++ == MAX_RECOVERY_PAGES) {
                    recoveryCursors[owner] = after ?: break
                    break
                }
                val paths = reader.findMissingPhotos(account, after)
                if (paths == null) {
                    recoveryUnsupported += owner
                    break
                }
                for (path in paths) {
                    // The reader refuses other accounts' paths already; the file is only ever this account's own.
                    if (GiftPhotoFiles.ownerOf(path) != owner) continue
                    if (!files.exists(path)) {
                        if (transfers.isNamed(path, owner)) unrecoverable++
                    } else if (transfers.queueRecoveryUpload(path, owner, clock.instant()) != -1L) {
                        queued++
                    }
                }
                if (paths.size < MISSING_PHOTOS_PAGE) {
                    recoveryCursors.remove(owner)
                    break
                }
                after = paths.last()
            }
        } catch (e: RemoteException) {
            // Nothing was lost: the next drain asks again.
            Log.w(TAG, "Missing-photo check failed: ${e.failure}")
            val refused = e.failure == RemoteFailure.UNAUTHENTICATED || e.failure == RemoteFailure.ACCOUNT_MISMATCH
            return PhotoRecovery(queued, unrecoverable, sessionRefused = refused)
        }
        if (queued > 0 || unrecoverable > 0) Log.w(TAG, "Missing photos: $queued queued again, $unrecoverable not on this device")
        return PhotoRecovery(queued, unrecoverable, sessionRefused = false)
    }

    // Per process: a restart only means starting from the first path again.
    private val recoveryCursors = ConcurrentHashMap<UUID, String>()
    private val recoveryUnsupported: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    suspend fun upload(account: RemoteAccount): PhotoTransferResult {
        val owner = account.ownerUserId
        var transient = 0
        for (transfer in transfers.getAll(owner, PhotoTransferKind.UPLOAD)) {
            val bytes = files.read(transfer.path)
            if (bytes == null) {
                // Cannot happen through this app (the file is written before the transfer); kept
                // so a lost file cannot hold the row back for ever. The row keeps the path and
                // shows the photo as unavailable.
                Log.w(TAG, "Photo to upload is missing on this device")
                transfers.delete(transfer.path, owner)
                continue
            }
            // Asked again right before the call: a removal since the list was read cancelled it.
            if (transfers.find(transfer.path, owner)?.kind != PhotoTransferKind.UPLOAD) continue
            try {
                remote.upload(account, transfer.path, bytes)
                // A photo removed while it was uploading is now an object no row here names; it is
                // queued for deletion like any removed photo, so it never stays behind.
                if (transfers.deleteUpload(transfer.path, owner) == 0) {
                    transfers.queueUnnamedDeletion(transfer.path, owner, transfer.entityType, transfer.entityId, clock.instant())
                }
            } catch (e: RemoteException) {
                transfers.recordFailure(transfer.path, owner, e.failure.name)
                when (e.failure) {
                    RemoteFailure.UNAUTHENTICATED, RemoteFailure.ACCOUNT_MISMATCH -> return PhotoTransferResult(transient, sessionRefused = true)
                    RemoteFailure.NETWORK, RemoteFailure.SERVER -> transient++
                    else -> Unit
                }
            }
        }
        return PhotoTransferResult(transient, sessionRefused = false)
    }

    /**
     * Deletes the objects of photos no row names any more.
     *
     * This device's rows are not enough to tell: a removal that lost a conflict is settled before
     * the pull brings the winning row, which may still name the photo. So the backend is asked
     * first, and a photo any of its rows names stays. Its deletion waits, and is forgotten once a
     * row here names the photo again; until then a failed pull, a restart or a failed lookup only
     * leaves it waiting.
     */
    suspend fun deleteUnused(account: RemoteAccount): PhotoTransferResult {
        val owner = account.ownerUserId
        val named = namedPaths(owner)
        val pending = transfers.getAll(owner, PhotoTransferKind.DELETE)
        // A row here names the photo again, which only the backend's row can have brought: it is
        // kept, by every device.
        pending.filter { it.path in named }.forEach { transfers.delete(it.path, owner) }
        val unnamed = pending.filter { transfer ->
            // That row's change not pushed yet: the backend's copy of the row still names the object.
            transfer.path !in named && operations.findForEntity(transfer.entityType, transfer.entityId) == null
        }
        if (unnamed.isEmpty()) return PhotoTransferResult(0, sessionRefused = false)
        var attempted = unnamed
        return try {
            val stillNamed = reader.findPhotoReferences(account, unnamed.map { it.path })
            attempted = unnamed.filter { it.path !in stillNamed }
            if (attempted.isNotEmpty()) {
                remote.delete(account, attempted.map { it.path })
                attempted.forEach { transfers.delete(it.path, owner) }
            }
            PhotoTransferResult(0, sessionRefused = false)
        } catch (e: RemoteException) {
            attempted.forEach { transfers.recordFailure(it.path, owner, e.failure.name) }
            when (e.failure) {
                RemoteFailure.UNAUTHENTICATED, RemoteFailure.ACCOUNT_MISMATCH -> PhotoTransferResult(0, sessionRefused = true)
                RemoteFailure.NETWORK, RemoteFailure.SERVER -> PhotoTransferResult(attempted.size, sessionRefused = false)
                else -> PhotoTransferResult(0, sessionRefused = false)
            }
        }
    }

    /**
     * Deletes the owner's photo files that no row names and no transfer needs: replaced photos,
     * downloads of photos replaced elsewhere, and photos picked in an editor that was left without
     * saving. Files younger than [UNSAVED_GRACE] are kept, so an editor still open keeps its pick.
     */
    suspend fun pruneLocal(owner: UUID) {
        val needed = namedPaths(owner) + transfers.getPaths(owner)
        val cutoff = clock.millis() - UNSAVED_GRACE.toMillis()
        files.list(owner)
            .filter { (path, modified) -> path !in needed && modified < cutoff }
            .forEach { (path, _) -> files.delete(path) }
    }

    private suspend fun namedPaths(owner: UUID): Set<String> =
        (gifts.getPhotoPaths(owner) + ideas.getPhotoPaths(owner) + people.getPhotoPaths(owner) + wishes.getPhotoPaths(owner)).toSet()

    private companion object {
        const val TAG = "GiftPhotoSync"
        val UNSAVED_GRACE: Duration = Duration.ofDays(1)
        const val MAX_RECOVERY_PAGES = 10
    }
}

/**
 * [queued]: uploads queued again for stale references; [unrecoverable]: stale references whose file
 * this device does not have; [sessionRefused]: the token was not accepted.
 */
data class PhotoRecovery(val queued: Int, val unrecoverable: Int, val sessionRefused: Boolean)

/** [transientFailures]: worth trying again later; [sessionRefused]: the token was not accepted. */
data class PhotoTransferResult(val transientFailures: Int, val sessionRefused: Boolean)
