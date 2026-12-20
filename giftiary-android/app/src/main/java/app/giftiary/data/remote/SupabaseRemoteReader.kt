package app.giftiary.data.remote

import app.giftiary.data.photos.GiftPhotoFiles
import app.giftiary.data.remote.dto.RemoteGift
import app.giftiary.data.remote.dto.RemoteGiftIdea
import app.giftiary.data.remote.dto.RemoteOccasion
import app.giftiary.data.remote.dto.RemotePerson
import app.giftiary.data.remote.dto.RemotePhotoReference
import app.giftiary.data.remote.dto.RemoteRow
import app.giftiary.data.remote.dto.RemoteSyncMutation
import app.giftiary.data.remote.dto.RemoteWish
import app.giftiary.data.remote.dto.RemoteWishlist
import io.github.jan.supabase.postgrest.exception.PostgrestRestException
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Columns
import io.github.jan.supabase.postgrest.query.Order
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * [RemoteReader] over PostgREST. Each call gets its own client bound to the captured account.
 *
 * Tables are read in pages by keyset: `owner_user_id = A and id > <last id of the previous page>
 * order by id limit pageSize`, so every row is read exactly once even when the table is larger
 * than any single response. Reading stops at the first empty page rather than the first short
 * one, because the server may cap a response below the requested limit.
 *
 * The owner filter only narrows the query; row level security is what restricts it. Every row is
 * still checked to belong to the account, so a response for anyone else is never handed on.
 */
class SupabaseRemoteReader(
    private val clients: AccountBoundClients,
    private val pageSize: Int = PAGE_SIZE,
) : RemoteReader {

    init {
        require(pageSize > 0) { "pageSize must be positive" }
    }

    override suspend fun fetchPeople(account: RemoteAccount): List<RemotePerson> = fetchAll(account, "people")

    override suspend fun fetchOccasions(account: RemoteAccount): List<RemoteOccasion> = fetchAll(account, "occasions")

    override suspend fun fetchGiftIdeas(account: RemoteAccount): List<RemoteGiftIdea> = fetchAll(account, "gift_ideas")

    override suspend fun fetchGifts(account: RemoteAccount): List<RemoteGift> = fetchAll(account, "gifts")

    override suspend fun fetchWishlists(account: RemoteAccount): List<RemoteWishlist> = fetchAll(account, "wishlists")

    override suspend fun fetchWishes(account: RemoteAccount): List<RemoteWish> = fetchAll(account, "wishes")

    override suspend fun findPerson(account: RemoteAccount, id: UUID): RemotePerson? = findRow(account, "people", id)

    override suspend fun findOccasion(account: RemoteAccount, id: UUID): RemoteOccasion? = findRow(account, "occasions", id)

    override suspend fun findGiftIdea(account: RemoteAccount, id: UUID): RemoteGiftIdea? = findRow(account, "gift_ideas", id)

    override suspend fun findGift(account: RemoteAccount, id: UUID): RemoteGift? = findRow(account, "gifts", id)

    override suspend fun findWishlist(account: RemoteAccount, id: UUID): RemoteWishlist? = findRow(account, "wishlists", id)

    override suspend fun findWish(account: RemoteAccount, id: UUID): RemoteWish? = findRow(account, "wishes", id)

    override suspend fun findGiftBySourceIdea(account: RemoteAccount, giftIdeaId: UUID): RemoteGift? {
        val rows = clients.call(account) { client ->
            client.from("gifts").select {
                filter {
                    eq("source_gift_idea_id", giftIdeaId)
                    eq("owner_user_id", account.ownerUserId)
                }
                // Two, so that a second row is seen and refused rather than cut off.
                limit(2)
            }.decodeList<RemoteGift>()
        }
        // Evidence that another gift holds the idea, so an untrustworthy answer is an error, never "none".
        if (rows.isEmpty()) return null
        val row = rows.singleOrNull() ?: throw RemoteException(RemoteFailure.SERVER)
        if (row.sourceGiftIdeaId != giftIdeaId) throw RemoteException(RemoteFailure.SERVER)
        requireOwner(account, row.ownerUserId)
        return row
    }

    override suspend fun findPhotoReferences(account: RemoteAccount, paths: Collection<String>): Set<String> {
        val named = HashSet<String>()
        for (chunk in paths.toSet().chunked(PHOTO_PATHS_PER_REQUEST)) {
            for (table in PHOTO_TABLES) {
                // Paged like a full read: a page cut short by the server must not hide a row
                // that still names the photo.
                clients.call(account) { client ->
                    var after: UUID? = null
                    val seen = HashSet<UUID>()
                    while (true) {
                        val page = client.from(table).select(Columns.list("id", "owner_user_id", "photo_path")) {
                            filter {
                                eq("owner_user_id", account.ownerUserId)
                                isIn("photo_path", chunk)
                                after?.let { gt("id", it) }
                            }
                            order("id", Order.ASCENDING)
                            limit(pageSize.toLong())
                        }.decodeList<RemotePhotoReference>()
                        if (page.isEmpty()) break
                        page.forEach { row ->
                            requireOwner(account, row.ownerUserId)
                            // An answer naming a path that was not asked about cannot be trusted
                            // to have named those that were.
                            if (row.photoPath !in chunk || !seen.add(row.id)) throw RemoteException(RemoteFailure.SERVER)
                            named += row.photoPath
                        }
                        after = page.last().id
                    }
                }
            }
        }
        return named
    }

    override suspend fun findMissingPhotos(account: RemoteAccount, after: String?): List<String>? {
        val page = clients.call(account) { client ->
            try {
                client.postgrest.rpc(
                    "missing_photo_paths",
                    buildJsonObject {
                        put("p_after", after)
                        put("p_limit", MISSING_PHOTOS_PAGE)
                    },
                ).decodeList<String>()
            } catch (e: PostgrestRestException) {
                // PostgREST's "no such function": a backend from before the function.
                if (e.code == "PGRST202") null else throw e
            }
        } ?: return null
        // Only this account's own photo paths, in order after the cursor: anything else means the
        // answer is not the one asked for, and nothing may be uploaded on its word.
        if (page.size > MISSING_PHOTOS_PAGE) throw RemoteException(RemoteFailure.SERVER)
        var previous = after
        for (path in page) {
            if (GiftPhotoFiles.ownerOf(path) != account.ownerUserId) throw RemoteException(RemoteFailure.SERVER)
            if (previous != null && path <= previous) throw RemoteException(RemoteFailure.SERVER)
            previous = path
        }
        return page
    }

    override suspend fun findMutation(account: RemoteAccount, mutationId: UUID): RemoteSyncMutation? {
        val rows = clients.call(account) { client ->
            client.from("sync_mutations").select {
                filter {
                    eq("mutation_id", mutationId)
                    eq("owner_user_id", account.ownerUserId)
                }
                // Two, not one: a second row must be seen to be refused, not hidden by the limit.
                limit(2)
            }.decodeList<RemoteSyncMutation>()
        }
        // This is proof of a commit, so anything but no row or exactly the requested one is an
        // error; a response that cannot be trusted must never pass as "not found" either.
        if (rows.isEmpty()) return null
        val row = rows.singleOrNull() ?: throw RemoteException(RemoteFailure.SERVER)
        if (row.mutationId != mutationId) throw RemoteException(RemoteFailure.SERVER)
        requireOwner(account, row.ownerUserId)
        return row
    }

    private suspend inline fun <reified T : RemoteRow> findRow(account: RemoteAccount, table: String, id: UUID): T? {
        val rows = clients.call(account) { client ->
            client.from(table).select {
                filter {
                    eq("id", id)
                    eq("owner_user_id", account.ownerUserId)
                }
                // Two, so that a second row is seen and refused rather than cut off.
                limit(2)
            }.decodeList<T>()
        }
        if (rows.isEmpty()) return null
        val row = rows.singleOrNull() ?: throw RemoteException(RemoteFailure.SERVER)
        if (row.id != id) throw RemoteException(RemoteFailure.SERVER)
        requireOwner(account, row.ownerUserId)
        return row
    }

    private suspend inline fun <reified T : RemoteRow> fetchAll(account: RemoteAccount, table: String): List<T> =
        clients.call(account) { client ->
            val rows = mutableListOf<T>()
            val seen = HashSet<UUID>()
            var after: UUID? = null
            while (true) {
                val page = client.from(table).select {
                    filter {
                        eq("owner_user_id", account.ownerUserId)
                        after?.let { gt("id", it) }
                    }
                    order("id", Order.ASCENDING)
                    limit(pageSize.toLong())
                }.decodeList<T>()
                if (page.isEmpty()) break
                page.forEach { row ->
                    requireOwner(account, row.ownerUserId)
                    // A repeated row means the paging went wrong; stop instead of looping.
                    if (!seen.add(row.id)) throw RemoteException(RemoteFailure.SERVER)
                }
                rows += page
                after = page.last().id
            }
            rows
        }

    private fun requireOwner(account: RemoteAccount, ownerUserId: UUID) {
        if (ownerUserId != account.ownerUserId) throw RemoteException(RemoteFailure.SERVER)
    }

    companion object {
        // Below the default PostgREST response cap of Supabase projects (1000 rows).
        const val PAGE_SIZE = 500

        // Keeps a lookup's URL short: a path is about 80 characters once quoted.
        const val PHOTO_PATHS_PER_REQUEST = 40

        /** The tables whose rows name photos in the gift photo bucket. */
        val PHOTO_TABLES = listOf("gifts", "gift_ideas", "people", "wishes")
    }
}
