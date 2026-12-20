package app.giftiary.m2

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.giftiary.data.local.GiftiaryDatabase
import app.giftiary.data.local.entity.PersonEntity
import app.giftiary.data.local.entity.PhotoTransferEntity
import app.giftiary.data.local.entity.PhotoTransferKind
import app.giftiary.data.local.entity.RemoteState
import app.giftiary.data.local.entity.SyncEntityType
import app.giftiary.data.photos.GiftPhotoFiles
import app.giftiary.data.photos.GiftPhotoSync
import app.giftiary.data.remote.AccountBoundClients
import app.giftiary.data.remote.RemoteAccount
import app.giftiary.data.remote.RemoteException
import app.giftiary.data.remote.RemoteFailure
import app.giftiary.data.remote.SupabaseGiftPhotoRemote
import app.giftiary.data.remote.SupabaseRemoteReader
import io.github.jan.supabase.postgrest.from
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * M2 (PR-18, vehicle (a)): MC-15's photo-reference rules against a real local Supabase stack, through
 * the app's own remote classes. R1–R5 of `docs/audit/2026-12-16-mc-15-follow-up.md` §6, and R6 for
 * `missing_photo_paths`.
 *
 * Never part of the normal unit tests: Gradle runs this package only with `-Pm2`. The job gives the
 * isolated stack's loopback URL and keys in M2_SUPABASE_URL, M2_PUBLISHABLE_KEY and M2_SECRET_KEY,
 * and M2_DELETE_GUARD=1 when PR #51's migrations are applied. Synthetic accounts only; assertion
 * messages name cases, never tokens, emails or paths. The stack is thrown away after the job, so the
 * accounts are not cleaned up here.
 */
@RunWith(RobolectricTestRunner::class)
class PhotoReferenceIntegrationTest {

    private val url = env("M2_SUPABASE_URL")
    private val publishableKey = env("M2_PUBLISHABLE_KEY")
    private val secretKey = env("M2_SECRET_KEY")
    private val http = HttpClient(OkHttp)
    private val clients = AccountBoundClients(url, publishableKey, OkHttp.create())
    private val reader = SupabaseRemoteReader(clients)
    private val storage = SupabaseGiftPhotoRemote(clients)
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var database: GiftiaryDatabase

    @Before
    fun setUp() {
        val host = URI(url).host
        check(host == "127.0.0.1" || host == "localhost") { "M2 runs against a loopback stack only" }
        database = Room.inMemoryDatabaseBuilder(context, GiftiaryDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        database.close()
        http.close()
    }

    @Test
    fun `R1 the reference lookup with the owner's token sees the owner's soft-deleted rows`() = runBlocking {
        val alice = newAccount()
        val photo = photoOf(alice)
        val person = insertPerson(alice, photo)
        softDelete(alice, person)

        assertEquals("a deleted own row still names the photo", setOf(photo), reader.findPhotoReferences(alice, listOf(photo)))
    }

    @Test
    fun `R2 another account's rows are never part of the answer`() = runBlocking {
        val alice = newAccount()
        val bob = newAccount()
        val bobs = photoOf(bob)
        insertPerson(bob, bobs)

        assertEquals("Alice's lookup of Bob's path", emptySet<String>(), reader.findPhotoReferences(alice, listOf(bobs)))
        assertEquals("Bob's own lookup", setOf(bobs), reader.findPhotoReferences(bob, listOf(bobs)))
    }

    @Test
    fun `R3 with the delete guard, deleting an object a row names is refused and the object stays`() = runBlocking {
        assumeTrue("PR #51's guard applied", System.getenv("M2_DELETE_GUARD") == "1")
        val alice = newAccount()
        val photo = photoOf(alice)
        storage.upload(alice, photo, JPEG)
        insertPerson(alice, photo)

        val refused = runCatching { storage.delete(alice, listOf(photo)) }.exceptionOrNull()
        assertTrue("the delete is refused", refused is RemoteException)
        // Storage answers the guard's 42501 with HTTP 400, which is no PostgREST code: SERVER, never NETWORK.
        assertEquals("the refusal is the backend's", RemoteFailure.SERVER, (refused as RemoteException).failure)
        assertArrayEquals("the object stays, unchanged", JPEG, storage.download(alice, photo))
    }

    @Test
    fun `R4 an object no row names is deleted`() = runBlocking {
        val alice = newAccount()
        val photo = photoOf(alice)
        storage.upload(alice, photo, JPEG)

        storage.delete(alice, listOf(photo))

        assertFalse("the object is gone", exists(alice, photo))
    }

    @Test
    fun `R5 a pending deletion waits while the backend's row names the photo, and runs once it does not`() = runBlocking {
        val alice = newAccount()
        val photo = photoOf(alice)
        storage.upload(alice, photo, JPEG)
        val person = insertPerson(alice, photo)
        // This device removed the photo and lost the conflict: its row names nothing, the backend's still does.
        database.personDao().insert(localPerson(person, alice))
        database.photoTransferDao().put(
            PhotoTransferEntity(photo, alice.ownerUserId, SyncEntityType.PERSON, person, PhotoTransferKind.DELETE, Instant.now(), 0, null),
        )
        val sync = photoSync()

        sync.deleteUnused(alice)
        assertTrue("kept while the backend names it", exists(alice, photo))

        clearPhoto(alice, person)
        sync.deleteUnused(alice)
        assertFalse("deleted once no row names it", exists(alice, photo))
        assertEquals(emptyList<PhotoTransferEntity>(), database.photoTransferDao().getAll(alice.ownerUserId, PhotoTransferKind.DELETE))
    }

    @Test
    fun `R6 missing_photo_paths lists only the owner's live rows whose objects are gone`() = runBlocking {
        val alice = newAccount()
        val bob = newAccount()
        val present = photoOf(alice).also { storage.upload(alice, it, JPEG); insertPerson(alice, it) }
        val gone = photoOf(alice).also { insertPerson(alice, it) }
        val deleted = photoOf(alice).also { softDelete(alice, insertPerson(alice, it)) }
        photoOf(bob).also { insertPerson(bob, it) }

        val missing = checkNotNull(reader.findMissingPhotos(alice, after = null)) { "the function is applied" }

        assertEquals("only the live row's missing photo", listOf(gone), missing)
        assertFalse(present in missing || deleted in missing)
    }

    // ---- the stack ----

    /** A confirmed synthetic account, signed in: its captured token. */
    private suspend fun newAccount(): RemoteAccount {
        val email = "m2-${UUID.randomUUID()}@example.test"
        val password = UUID.randomUUID().toString()
        val created = http.post("$url/auth/v1/admin/users") {
            header("apikey", secretKey)
            header("Authorization", "Bearer $secretKey")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("email", email); put("password", password); put("email_confirm", true) }.toString())
        }
        check(created.status.isSuccess()) { "account creation refused: HTTP ${created.status.value}" }
        val id = UUID.fromString(Json.parseToJsonElement(created.bodyAsText()).jsonObject.getValue("id").jsonPrimitive.content)
        val token = http.post("$url/auth/v1/token?grant_type=password") {
            header("apikey", publishableKey)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("email", email); put("password", password) }.toString())
        }
        check(token.status.isSuccess()) { "sign-in refused: HTTP ${token.status.value}" }
        val access = Json.parseToJsonElement(token.bodyAsText()).jsonObject.getValue("access_token").jsonPrimitive.content
        return RemoteAccount.capture(id, access)
    }

    private fun photoOf(account: RemoteAccount) = "${account.ownerUserId}/${UUID.randomUUID()}.jpg"

    private suspend fun insertPerson(account: RemoteAccount, photo: String?): UUID {
        val id = UUID.randomUUID()
        clients.withClient(account) { client ->
            client.from("people").insert(
                buildJsonObject {
                    put("id", id.toString())
                    put("owner_user_id", account.ownerUserId.toString())
                    put("name", "Synthetic")
                    put("photo_path", photo)
                    put("last_mutation_id", UUID.randomUUID().toString())
                },
            )
        }
        return id
    }

    private suspend fun softDelete(account: RemoteAccount, id: UUID) = change(account, id) { put("deleted_at", Instant.now().toString()) }

    private suspend fun clearPhoto(account: RemoteAccount, id: UUID) = change(account, id) { put("photo_path", null as String?) }

    private suspend fun change(account: RemoteAccount, id: UUID, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
        clients.withClient(account) { client ->
            client.from("people").update(
                buildJsonObject {
                    fields()
                    put("last_mutation_id", UUID.randomUUID().toString())
                },
            ) { filter { eq("id", id) } }
        }
    }

    private suspend fun exists(account: RemoteAccount, path: String): Boolean =
        runCatching { storage.download(account, path) }.isSuccess

    private fun localPerson(id: UUID, account: RemoteAccount) = PersonEntity(
        id = id, ownerUserId = account.ownerUserId, name = "Synthetic", relationship = null, photoPath = null,
        linkedUserId = null, version = 2, remoteState = RemoteState.SYNCED, createdAt = Instant.now(), updatedAt = Instant.now(), deletedAt = null,
    )

    private fun photoSync(): GiftPhotoSync {
        val dir = File(context.filesDir, "m2-${UUID.randomUUID()}")
        val files = GiftPhotoFiles(object : ContextWrapper(context) { override fun getFilesDir(): File = dir })
        return GiftPhotoSync(
            database.photoTransferDao(), database.giftDao(), database.giftIdeaDao(), database.personDao(), database.wishDao(),
            database.syncOperationDao(), files, storage, reader, Clock.systemUTC(),
        )
    }

    private companion object {
        // The smallest JPEG Storage's bucket accepts by type; the bytes are never decoded.
        val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

        fun env(name: String): String = checkNotNull(System.getenv(name)) { "$name is not set: M2 needs a local stack" }
    }
}
