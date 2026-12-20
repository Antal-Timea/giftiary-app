package app.giftiary.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.giftiary.data.local.GiftiaryDatabase
import app.giftiary.data.local.SyncOperationQueue
import app.giftiary.data.local.SyncReconciler
import app.giftiary.data.local.entity.PhotoTransferEntity
import app.giftiary.data.local.entity.PhotoTransferKind
import app.giftiary.data.local.entity.SyncConflictEntity
import app.giftiary.data.local.entity.SyncEntityType
import app.giftiary.data.photos.CameraCaptures
import app.giftiary.data.photos.GiftPhotoFiles
import app.giftiary.data.photos.GiftPhotoProcessor
import app.giftiary.data.photos.GiftPhotoRepositoryImpl
import app.giftiary.data.photos.GiftPhotoSync
import app.giftiary.data.remote.RemoteAccounts
import app.giftiary.data.remote.RemoteException
import app.giftiary.data.remote.RemoteFailure
import app.giftiary.data.remote.RemoteTestData.token
import app.giftiary.data.remote.dto.RemoteGiftFields
import app.giftiary.data.remote.dto.RemoteGiftIdeaFields
import app.giftiary.data.remote.dto.RemotePersonFields
import app.giftiary.data.remote.toRemoteFields
import app.giftiary.data.repository.GiftIdeaRepositoryImpl
import app.giftiary.data.repository.GiftRepositoryImpl
import app.giftiary.data.repository.PersonRepositoryImpl
import app.giftiary.data.sync.FakeBackend.Behavior
import app.giftiary.domain.model.GiftDirection
import app.giftiary.domain.model.GiftIdeaStatus
import app.giftiary.domain.model.PhotoEdit
import app.giftiary.domain.repository.GiftDetails
import app.giftiary.domain.repository.GiftIdeaDetails
import app.giftiary.testing.FakeActiveOwner
import app.giftiary.testing.FakeGiftPhotoRemote
import app.giftiary.testing.FakeSyncScheduler
import app.giftiary.testing.MutableClock
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionSource
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.createSupabaseClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Two devices of one account, each with its own Room database, photo files, session and
 * [ForegroundSyncCoordinator] (with the real [SyncRunner], [SyncPusher], [SyncPuller] and
 * [GiftPhotoSync]), sharing one [FakeBackend] and one Storage. Scenario ids are those of the
 * multi-client sync test plan (docs/audit/2026-12-16-multi-client-sync-test-plan.md).
 *
 * A device is offline simply by not draining; drains run one at a time, on the test scheduler, so
 * nothing waits on wall time. After each scenario both devices must hold exactly the backend's rows,
 * at its versions, with nothing queued, and exactly the conflicts the app keeps.
 */
@OptIn(ExperimentalCoroutinesApi::class, SupabaseInternal::class)
@RunWith(RobolectricTestRunner::class)
class TwoClientSyncTest {

    private val alice = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dispatcher = StandardTestDispatcher()
    private val appScope = CoroutineScope(dispatcher + SupervisorJob())
    private val storage = FakeGiftPhotoRemote()
    private lateinit var backend: FakeBackend
    private lateinit var a: Device
    private lateinit var b: Device

    @Before
    fun setUp() {
        val databaseA = newDatabase()
        val databaseB = newDatabase()
        backend = FakeBackend(databaseA, databaseB)
        backend.objectExists = { it in storage.objects }
        a = Device("a", databaseA)
        b = Device("b", databaseB)
    }

    @After
    fun tearDown() {
        assertFalse("a request was made inside a Room transaction", backend.requestInsideTransaction)
        a.database.close()
        b.database.close()
    }

    // ---- convergence ----

    @Test
    fun `MC-01 a person and gift made on one device reach the other exactly once`() = test {
        val anna = b.people.addPerson("Anna", null)
        val gift = b.gifts.addGift(giftFor(anna.id))

        assertEquals(DrainOutcome.DONE, b.drain())
        assertEquals(DrainOutcome.DONE, a.drain())

        assertEquals(listOf(anna.id, gift.id), backend.writes.map { it.entityId })
        assertTrue("only B wrote", backend.writes.all { it.token == b.token })
        assertNotNull(a.gifts.getGift(gift.id))
        assertConverged()
        assertNoConflicts()
    }

    @Test
    fun `MC-06 rows both devices made offline all reach both, with no merging by content`() = test {
        val annaOfA = a.people.addPerson("Anna", null)
        val giftOfA = a.gifts.addGift(giftFor(annaOfA.id))
        val annaOfB = b.people.addPerson("Anna", null)
        val giftOfB = b.gifts.addGift(giftFor(annaOfB.id))

        a.drain()
        b.drain()
        a.drain()

        for (device in listOf(a, b)) {
            assertEquals(setOf(annaOfA.id, annaOfB.id), device.people.observePeople().first().map { it.id }.toSet())
            assertEquals(setOf(giftOfA.id, giftOfB.id), device.gifts.observeGifts().first().map { it.gift.id }.toSet())
        }
        assertEquals(4, backend.writes.size)
        assertConverged()
        assertNoConflicts()
    }

    @Test
    fun `MC-11 a person deleted before its first sync still reaches the other device as a tombstone, with its gift`() = test {
        val anna = a.people.addPerson("Anna", null)
        val gift = a.gifts.addGift(giftFor(anna.id))
        a.people.deletePerson(anna.id)

        a.drain()
        b.drain()

        assertEquals("one insert each, the person already deleted", listOf(anna.id, gift.id), backend.writes.map { it.entityId })
        assertNotNull((backend.rows.getValue(anna.id).fields as RemotePersonFields).deletedAt)
        assertNull(b.people.getPerson(anna.id))
        val shown = checkNotNull(b.gifts.getGift(gift.id))
        assertEquals("the gift still shows who it was for", anna.id, shown.recipient?.id)
        assertConverged()
        assertNoConflicts()
    }

    @Test
    fun `MC-10 a gift made offline for a person deleted on the other device still syncs and keeps its person`() = test {
        val anna = syncedPerson("Anna")
        a.people.deletePerson(anna)
        a.drain()
        // B, offline, has not seen the deletion.
        val gift = b.gifts.addGift(giftFor(anna))

        assertEquals(DrainOutcome.DONE, b.drain())
        a.drain()

        assertEquals(1, backend.rows.getValue(gift.id).version)
        for (device in listOf(a, b)) {
            assertNull("${device.name} shows the person deleted", device.people.getPerson(anna))
            // Q3 as the domain answers it today: the gift stays, naming its deleted person.
            assertEquals(anna, device.gifts.getGift(gift.id)?.recipient?.id)
        }
        assertConverged()
        assertNoConflicts()
    }

    // ---- conflicts ----

    @Test
    fun `MC-02 edits of different fields on both devices, the first push wins and the other is kept as a conflict`() = test {
        val anna = syncedPerson("Anna")
        a.people.updatePerson(anna, "Anna K.", null)
        a.drain()
        a.people.updatePerson(anna, "Anna Kovács", null)
        a.drain()
        b.drain()
        assertEquals(3, backend.rows.getValue(anna).version)

        a.people.updatePerson(anna, "Anna Kovács-Nagy", null)
        b.people.updatePerson(anna, "Anna Kovács", "Sister")
        val losing = b.personFields(anna)
        a.drain()
        b.drain()
        a.drain()

        assertEquals(RemotePersonFields("Anna Kovács-Nagy", null, null, null, null), backend.rows.getValue(anna).fields)
        assertEquals(4, backend.rows.getValue(anna).version)
        assertEquals("no field of B's is merged in", "Anna Kovács-Nagy" to null, b.people.getPerson(anna)?.let { it.name to it.relationship })
        assertConverged()
        assertEquals(emptyList<Conflict>(), a.conflicts())
        assertEquals(listOf(Conflict(SyncEntityType.PERSON, anna, baseVersion = 3, remoteVersion = 4, losing)), b.conflicts())
    }

    @Test
    fun `MC-03 edits of the same field on both devices are not merged and the loser is kept as a conflict`() = test {
        val anna = syncedPerson("Anna")
        a.people.updatePerson(anna, "Anna from A", null)
        b.people.updatePerson(anna, "Anna from B", null)
        val losing = b.personFields(anna)

        a.drain()
        b.drain()
        a.drain()

        assertEquals("Anna from A", b.people.getPerson(anna)?.name)
        assertConverged()
        assertEquals(emptyList<Conflict>(), a.conflicts())
        assertEquals(listOf(Conflict(SyncEntityType.PERSON, anna, baseVersion = 1, remoteVersion = 2, losing)), b.conflicts())
    }

    @Test
    fun `MC-04 a deletion pushed first beats an edit pending on the other device, and the gift does not come back`() = test {
        val anna = syncedPerson("Anna")
        val gift = syncedGift(anna)
        b.editGift(gift) { it.copy(name = "Red scarf") }
        val losing = b.giftFields(gift)
        a.gifts.deleteGift(gift)

        a.drain()
        b.drain()
        a.drain()

        assertNotNull((backend.rows.getValue(gift).fields as RemoteGiftFields).deletedAt)
        assertEquals("Scarf", (backend.rows.getValue(gift).fields as RemoteGiftFields).name)
        assertNull(a.gifts.getGift(gift))
        assertNull(b.gifts.getGift(gift))
        assertConverged()
        assertEquals(emptyList<Conflict>(), a.conflicts())
        assertEquals(listOf(Conflict(SyncEntityType.GIFT, gift, baseVersion = 1, remoteVersion = 2, losing)), b.conflicts())
    }

    @Test
    fun `MC-05 an edit pushed first beats a deletion pending on the other device, so the gift stays and the deletion is a conflict`() = test {
        val anna = syncedPerson("Anna")
        val gift = syncedGift(anna)
        a.gifts.deleteGift(gift)
        val losing = a.giftFields(gift)
        b.editGift(gift) { it.copy(name = "Red scarf") }

        b.drain()
        a.drain()
        b.drain()

        assertNull((backend.rows.getValue(gift).fields as RemoteGiftFields).deletedAt)
        assertEquals("the deleted gift is back on A, edited", "Red scarf", a.gifts.getGift(gift)?.gift?.name)
        assertConverged()
        assertNotNull(losing.deletedAt)
        assertEquals(listOf(Conflict(SyncEntityType.GIFT, gift, baseVersion = 1, remoteVersion = 2, losing)), a.conflicts())
        assertEquals(emptyList<Conflict>(), b.conflicts())
    }

    @Test
    fun `MC-07 an idea given on both devices offline ends with one gift and one archive, the loser kept as conflicts`() = test {
        val anna = syncedPerson("Anna")
        val idea = a.ideas.addGiftIdea(ideaFor(anna)).id
        a.drain()
        b.drain()

        val giftOfA = a.ideas.markAsGiven(idea, LocalDate.of(2026, 5, 12), null)
        val giftOfB = b.ideas.markAsGiven(idea, LocalDate.of(2026, 5, 13), null)
        val losingIdea = b.ideaFields(idea)
        val losingGift = b.giftFields(giftOfB.id)
        a.drain()
        b.drain()
        a.drain()

        assertEquals("archived once", 2, backend.rows.getValue(idea).version)
        assertNull("B's gift never reached the backend", backend.rows[giftOfB.id])
        for (device in listOf(a, b)) {
            assertEquals(listOf(giftOfA.id), device.gifts.observeGifts().first().map { it.gift.id })
        }
        assertConverged()
        assertEquals(emptyList<Conflict>(), a.conflicts())
        assertEquals(
            listOf(
                Conflict(SyncEntityType.GIFT_IDEA, idea, baseVersion = 1, remoteVersion = 2, losingIdea),
                Conflict(SyncEntityType.GIFT, giftOfB.id, baseVersion = 0, remoteVersion = 1, losingGift),
            ),
            b.conflicts(),
        )
    }

    @Test
    fun `MC-08 a pull leaves a change whose push is unsettled alone, and the next push settles it`() = test {
        val anna = syncedPerson("Anna")
        b.people.updatePerson(anna, "Anna from B", null)
        val losing = b.personFields(anna)
        a.people.updatePerson(anna, "Anna from A", null)
        a.drain()

        // B's send is lost and so is every look for evidence, until the pull reads the tables.
        backend.script += Behavior.LoseRequest
        backend.readFailure = RemoteFailure.SERVER
        backend.beforeFetch = { backend.readFailure = null }
        assertEquals(DrainOutcome.TRANSIENT, b.drain())

        val unsettled = b.database.personDao().findById(anna, alice)!!
        assertEquals("Anna from B" to 1L, unsettled.name to unsettled.version)
        assertNotNull(b.database.syncOperationDao().findForEntity(SyncEntityType.PERSON, anna)?.inFlightMutationId)

        b.drain()

        assertEquals("Anna from A", b.people.getPerson(anna)?.name)
        assertConverged()
        assertEquals(listOf(Conflict(SyncEntityType.PERSON, anna, baseVersion = 1, remoteVersion = 2, losing)), b.conflicts())
    }

    @Test
    fun `MC-09 a pull applies every newer row but the one still queued`() = test {
        val queued = syncedPerson("Anna")
        val other = syncedPerson("Béla")
        b.people.updatePerson(queued, "Anna from B", null)
        a.people.updatePerson(queued, "Anna from A", null)
        a.people.updatePerson(other, "Béla from A", null)
        val added = a.people.addPerson("Cecília", null)
        a.drain()

        val pulled = b.puller.pull(b.account())

        assertEquals(
            PullResult.Applied(inserted = 1, updated = 1, unchanged = 0, skippedQueued = 1, skippedStale = 0, skippedLocalOnly = 0),
            pulled,
        )
        assertEquals("Anna from B", b.people.getPerson(queued)?.name)
        assertEquals("Béla from A", b.people.getPerson(other)?.name)
        assertNotNull(b.people.getPerson(added.id))

        b.drain()
        assertConverged()
        assertEquals(1, b.conflicts().size)
    }

    // ---- photos ----

    @Test
    fun `MC-13 a device that never loaded a replaced photo shows none, then the new one after its pull`() = test {
        val anna = syncedPerson("Anna")
        val (gift, first) = syncedGiftWithPhoto(anna)
        val second = a.newPhoto(byteArrayOf(2))
        a.editGift(gift) { it.copy(photoPath = second) }
        storage.calls.clear()

        a.drain()

        assertEquals("the new photo goes up before, the old one away after the row", listOf("upload $second", "delete $first"), storage.calls)
        assertEquals("B's stale row names a deleted photo: a placeholder, no failure", null, b.photos.loadPhoto(first))
        b.drain()
        assertEquals(second, b.gifts.getGift(gift)?.gift?.photoPath)
        assertArrayEquals(byteArrayOf(2), b.photos.loadPhoto(second))
        assertEquals(setOf(second), storage.objects.keys)
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertConverged()
        assertNoConflicts()
    }

    @Test
    fun `MC-13 a device that had loaded a replaced photo prunes its copy once the row no longer names it`() = test {
        val anna = syncedPerson("Anna")
        val (gift, first) = syncedGiftWithPhoto(anna)
        assertArrayEquals(byteArrayOf(1), b.photos.loadPhoto(first))
        val second = a.newPhoto(byteArrayOf(2))
        a.editGift(gift) { it.copy(photoPath = second) }
        a.drain()

        assertArrayEquals("its own copy still shows", byteArrayOf(1), b.photos.loadPhoto(first))
        b.drain()
        assertEquals(second, b.gifts.getGift(gift)?.gift?.photoPath)
        // Pruning ran before the pull, and keeps files younger than a day anyway.
        assertTrue(b.files.exists(first))
        b.age(first)
        b.drain()

        assertFalse(b.files.exists(first))
        assertEquals(setOf(second), storage.objects.keys)
        assertConverged()
        assertNoConflicts()
    }

    @Test
    fun `MC-14 an offline photo replacement that loses its conflict leaves its upload as an unreferenced object`() = test {
        val anna = syncedPerson("Anna")
        val (gift, first) = syncedGiftWithPhoto(anna)
        val ofB = b.newPhoto(byteArrayOf(3))
        b.editGift(gift) { it.copy(photoPath = ofB) }
        val losing = b.giftFields(gift)
        val ofA = a.newPhoto(byteArrayOf(2))
        a.editGift(gift) { it.copy(photoPath = ofA) }

        a.drain()
        b.drain()
        a.drain()

        assertEquals(ofA, (backend.rows.getValue(gift).fields as RemoteGiftFields).photoPath)
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertFalse(first in storage.objects)
        // Q4, measured: GiftPhotoSync.deleteUnused never removes B's upload. It is a finding for
        // SEC-02 (quota), not a lost change: B's state is kept in the conflict. Backlog:
        // docs/audit/2026-12-16-mc-14-orphan-upload-backlog.md.
        assertEquals("orphaned objects", listOf(ofB), orphanedObjects())
        assertConverged()
        assertEquals(listOf(Conflict(SyncEntityType.GIFT, gift, baseVersion = 1, remoteVersion = 2, losing)), b.conflicts())
    }

    @Test
    fun `MC-15 a photo removal pushed first beats an edit pending elsewhere, and no row names a deleted object`() = test {
        val anna = syncedPerson("Anna")
        val (gift, first) = syncedGiftWithPhoto(anna)
        b.editGift(gift) { it.copy(name = "Red scarf") }
        val losing = b.giftFields(gift)
        a.editGift(gift) { it.copy(photoPath = null) }

        a.drain()
        b.drain()
        a.drain()

        assertFalse(first in storage.objects)
        assertNull(b.gifts.getGift(gift)?.gift?.photoPath)
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertEquals(emptyList<String>(), orphanedObjects())
        assertConverged()
        assertEquals(listOf(Conflict(SyncEntityType.GIFT, gift, baseVersion = 1, remoteVersion = 2, losing)), b.conflicts())
    }

    @Test
    fun `MC-15 a photo removal that loses its conflict does not delete the photo the winning row still names`() = test {
        val anna = syncedPerson("Anna")
        val (gift, first) = syncedGiftWithPhoto(anna)
        a.editGift(gift) { it.copy(photoPath = null) }
        val losing = a.giftFields(gift)
        b.editGift(gift) { it.copy(name = "Red scarf") }

        b.drain()
        a.drain()
        b.drain()

        assertEquals(first, (backend.rows.getValue(gift).fields as RemoteGiftFields).photoPath)
        assertEquals("the winning row names a photo that still exists", emptyList<String>(), deadPhotoReferences())
        assertTrue("the backend was asked before anything was deleted", backend.photoLookups.any { first in it })
        assertEquals(first, a.gifts.getGift(gift)?.gift?.photoPath)
        assertArrayEquals("A shows the photo again, loaded from Storage", byteArrayOf(1), a.photos.loadPhoto(first))
        assertEquals("the deletion is still waiting for this device to name the photo", listOf(first), a.pendingDeletions())

        a.drain()

        assertEquals("forgotten once a row here names it again", emptyList<String>(), a.pendingDeletions())
        assertTrue(first in storage.objects)
        assertConverged()
        assertEquals(listOf(Conflict(SyncEntityType.GIFT, gift, baseVersion = 1, remoteVersion = 2, losing)), a.conflicts())
    }

    @Test
    fun `MC-15 a photo replacement that loses its conflict keeps the old photo the winning row names`() = test {
        val anna = syncedPerson("Anna")
        val (gift, first) = syncedGiftWithPhoto(anna)
        val ofA = a.newPhoto(byteArrayOf(2))
        a.editGift(gift) { it.copy(photoPath = ofA) }
        val losing = a.giftFields(gift)
        b.editGift(gift) { it.copy(name = "Red scarf") }

        b.drain()
        a.drain()
        a.drain()
        b.drain()

        assertEquals(first, (backend.rows.getValue(gift).fields as RemoteGiftFields).photoPath)
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertArrayEquals(byteArrayOf(1), a.photos.loadPhoto(first))
        assertArrayEquals(byteArrayOf(1), b.photos.loadPhoto(first))
        assertEquals(emptyList<String>(), a.pendingDeletions())
        // The losing upload is MC-14's unreferenced object, not this one's concern.
        assertEquals("orphaned objects", listOf(ofA), orphanedObjects())
        assertConverged()
        assertEquals(listOf(Conflict(SyncEntityType.GIFT, gift, baseVersion = 1, remoteVersion = 2, losing)), a.conflicts())
    }

    @Test
    fun `MC-15 a deletion of a gift with a photo that loses its conflict keeps the photo of the gift that stays`() = test {
        val anna = syncedPerson("Anna")
        val (gift, first) = syncedGiftWithPhoto(anna)
        a.gifts.deleteGift(gift)
        b.editGift(gift) { it.copy(name = "Red scarf") }

        b.drain()
        a.drain()
        a.drain()

        assertEquals(first, (backend.rows.getValue(gift).fields as RemoteGiftFields).photoPath)
        assertNull((backend.rows.getValue(gift).fields as RemoteGiftFields).deletedAt)
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertEquals(first, a.gifts.getGift(gift)?.gift?.photoPath)
        assertArrayEquals(byteArrayOf(1), a.photos.loadPhoto(first))
        assertEquals(emptyList<String>(), a.pendingDeletions())
        assertConverged()
        assertEquals(listOf(SyncEntityType.GIFT to gift), a.conflicts().map { it.type to it.entityId })
    }

    @Test
    fun `MC-15 a photo moved to a gift given on the other device survives the idea's photo removal`() = test {
        val anna = syncedPerson("Anna")
        val photo = a.newPhoto(byteArrayOf(4))
        val idea = a.ideas.addGiftIdea(ideaFor(anna).copy(photo = PhotoEdit.Replace(photo))).id
        syncBoth()
        val given = b.ideas.markAsGiven(idea, LocalDate.of(2026, 5, 12), null)
        a.ideas.updateGiftIdea(idea, ideaFor(anna).copy(photo = PhotoEdit.Remove))

        b.drain()
        a.drain()
        a.drain()

        // The idea's own row no longer names the photo: only a check of every row keeps it.
        assertNull((backend.rows.getValue(idea).fields as RemoteGiftIdeaFields).photoPath)
        assertEquals(photo, (backend.rows.getValue(given.id).fields as RemoteGiftFields).photoPath)
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertArrayEquals(byteArrayOf(4), a.photos.loadPhoto(photo))
        assertEquals(emptyList<String>(), a.pendingDeletions())
        assertConverged()
    }

    @Test
    fun `MC-15 after a failed pull and a restart the deletion still waits, and is dropped once the winning row is pulled`() = test {
        val anna = syncedPerson("Anna")
        val (gift, first) = syncedGiftWithPhoto(anna)
        a.editGift(gift) { it.copy(photoPath = null) }
        b.editGift(gift) { it.copy(name = "Red scarf") }
        b.drain()

        backend.beforeFetch = { throw RemoteException(RemoteFailure.NETWORK) }
        a.drain()
        a.drain()

        assertTrue(first in storage.objects)
        assertNull("not pulled: A still shows its own losing state", a.gifts.getGift(gift)?.gift?.photoPath)
        assertEquals(listOf(first), a.pendingDeletions())

        a = Device("a", a.database)
        a.start()
        assertTrue(first in storage.objects)
        assertEquals("kept across the restart", listOf(first), a.pendingDeletions())

        backend.beforeFetch = {}
        assertEquals(DrainOutcome.DONE, a.drain())
        a.drain()

        assertTrue(first in storage.objects)
        assertEquals(first, a.gifts.getGift(gift)?.gift?.photoPath)
        assertEquals(emptyList<String>(), a.pendingDeletions())
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertConverged()
    }

    @Test
    fun `MC-15 a failed reference lookup deletes nothing, and the retry deletes the photo no row names`() = test {
        val anna = syncedPerson("Anna")
        val (gift, first) = syncedGiftWithPhoto(anna)
        a.editGift(gift) { it.copy(photoPath = null) }

        backend.beforePhotoLookup = { throw RemoteException(RemoteFailure.NETWORK) }
        a.drain()

        assertNull((backend.rows.getValue(gift).fields as RemoteGiftFields).photoPath)
        assertTrue("uncertain: the object stays", first in storage.objects)
        assertEquals(listOf(first), a.pendingDeletions())

        backend.beforePhotoLookup = {}
        assertEquals(DrainOutcome.DONE, a.drain())
        b.drain()

        assertFalse(first in storage.objects)
        assertEquals(emptyList<String>(), a.pendingDeletions())
        assertEquals(emptyList<String>(), orphanedObjects())
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertConverged()
        assertNoConflicts()
    }

    // ---- stale references: a live row names a photo whose object is gone ----

    @Test
    fun `MC-15R a stale reference is repaired by the device that still has the file, once`() = test {
        val anna = syncedPerson("Anna")
        val (_, photo) = syncedGiftWithPhoto(anna)
        // Gone as in API race I (the object deleted before a row named it again), or by an app
        // version before the reference check.
        storage.objects.remove(photo)
        storage.calls.clear()

        b.drain()
        assertEquals("B never loaded it: nothing to upload from", listOf(photo), deadPhotoReferences())
        assertEquals(emptyList<String>(), storage.calls)

        a.drain()
        a.drain()

        assertEquals("uploaded again from A's file, once", listOf("upload $photo"), storage.calls)
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertArrayEquals(byteArrayOf(1), b.photos.loadPhoto(photo))
        assertConverged()
        assertNoConflicts()
    }

    @Test
    fun `MC-15R two devices repairing the same photo leave one object and no error`() = test {
        val anna = syncedPerson("Anna")
        val (_, photo) = syncedGiftWithPhoto(anna)
        assertArrayEquals(byteArrayOf(1), b.photos.loadPhoto(photo))
        storage.objects.remove(photo)

        assertEquals(DrainOutcome.DONE, a.drain())
        storage.objects.remove(photo)
        assertEquals(DrainOutcome.DONE, b.drain())

        assertArrayEquals(byteArrayOf(1), storage.objects[photo])
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertEquals(emptyList<String>(), orphanedObjects())
        assertConverged()
    }

    @Test
    fun `MC-15R a photo removed on this device is never uploaded again on the backend's word`() = test {
        val anna = syncedPerson("Anna")
        val (gift, photo) = syncedGiftWithPhoto(anna)
        storage.objects.remove(photo)
        a.editGift(gift) { it.copy(photoPath = null) }
        storage.calls.clear()

        a.drain()
        b.drain()

        assertFalse(storage.calls.any { it.startsWith("upload") })
        assertFalse(photo in storage.objects)
        assertEquals(emptyList<String>(), orphanedObjects())
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertConverged()
    }

    @Test
    fun `MC-15R a photo only a deleted row names is not brought back`() = test {
        val anna = syncedPerson("Anna")
        val (gift, photo) = syncedGiftWithPhoto(anna)
        a.gifts.deleteGift(gift)
        syncBoth()
        storage.objects.remove(photo)
        storage.calls.clear()

        a.drain()
        b.drain()

        assertFalse(storage.calls.any { it.startsWith("upload") })
        assertFalse(photo in storage.objects)
        assertConverged()
    }

    @Test
    fun `MC-15R a failed missing-photo check changes nothing, and the next drain repairs`() = test {
        val anna = syncedPerson("Anna")
        val (_, photo) = syncedGiftWithPhoto(anna)
        storage.objects.remove(photo)

        backend.missingPhotoFailure = RemoteFailure.NETWORK
        a.drain()
        assertFalse(photo in storage.objects)

        backend.missingPhotoFailure = null
        a.drain()
        assertArrayEquals(byteArrayOf(1), storage.objects[photo])
        assertConverged()
    }

    @Test
    fun `MC-15R a repair never replaces a waiting transfer and queues once`() = test {
        val anna = syncedPerson("Anna")
        val (gift, photo) = syncedGiftWithPhoto(anna)
        val transfers = a.database.photoTransferDao()
        transfers.put(PhotoTransferEntity(photo, alice, SyncEntityType.GIFT, gift, PhotoTransferKind.DELETE, BASE_TIME, 0, null))

        assertEquals(-1L, transfers.queueRecoveryUpload(photo, alice, BASE_TIME))
        assertEquals(PhotoTransferKind.DELETE, transfers.find(photo, alice)?.kind)

        transfers.delete(photo, alice)
        assertTrue(transfers.queueRecoveryUpload(photo, alice, BASE_TIME) != -1L)
        assertEquals(-1L, transfers.queueRecoveryUpload(photo, alice, BASE_TIME))
        assertEquals(PhotoTransferKind.UPLOAD, transfers.find(photo, alice)?.kind)
        assertEquals(SyncEntityType.GIFT, transfers.find(photo, alice)?.entityType)
        assertEquals("another account's path is never queued", -1L,
            transfers.queueRecoveryUpload(photo, UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"), BASE_TIME))
    }

    @Test
    fun `MC-15R paths this device cannot repair never starve the ones after them`() = test {
        val anna = syncedPerson("Anna")
        val (_, photo) = syncedGiftWithPhoto(anna)
        storage.objects.remove(photo)
        // More than a drain's pages of paths before it that only the backend's rows name.
        backend.extraMissingPhotos = (1..1100).map { "$alice/00000000-0000-4000-8000-%012d.jpg".format(it) }
        backend.missingPhotoLookups.clear()

        a.drain()
        assertFalse("a drain reads a bounded number of pages", photo in storage.objects)
        assertEquals(10, backend.missingPhotoLookups.size)

        a.drain()
        assertArrayEquals("the next drain goes on from there", byteArrayOf(1), storage.objects[photo])
        assertEquals(12, backend.missingPhotoLookups.size)
        a.drain()
        assertEquals("and starts again from the first path once it reached the end", null, backend.missingPhotoLookups[12])
    }

    @Test
    fun `MC-15R a backend without the check is asked once, and syncing goes on as before`() = test {
        val anna = syncedPerson("Anna")
        syncedGiftWithPhoto(anna)
        backend.missingPhotosSupported = false
        backend.missingPhotoLookups.clear()

        assertEquals(DrainOutcome.DONE, a.drain())
        assertEquals(DrainOutcome.DONE, a.drain())

        assertEquals(1, backend.missingPhotoLookups.size)
        assertConverged()
    }

    @Test
    fun `MC-15R a refused account repairs nothing`() = test {
        val anna = syncedPerson("Anna")
        val (_, photo) = syncedGiftWithPhoto(anna)
        storage.objects.remove(photo)
        storage.calls.clear()

        backend.missingPhotoFailure = RemoteFailure.UNAUTHENTICATED
        assertEquals(DrainOutcome.SESSION_UNUSABLE, a.drain())

        assertFalse(storage.calls.any { it.startsWith("upload") })
        assertFalse(photo in storage.objects)
    }

    @Test
    fun `MC-15R a photo removed while its repair uploads is deleted again, never left behind`() = test {
        val anna = syncedPerson("Anna")
        val (gift, photo) = syncedGiftWithPhoto(anna)
        storage.objects.remove(photo)
        storage.duringUpload = { path -> if (path == photo) a.editGift(gift) { it.copy(photoPath = null) } }

        a.drain()
        storage.duringUpload = {}
        a.drain()
        b.drain()
        a.drain()

        assertFalse(photo in storage.objects)
        assertEquals(emptyList<String>(), orphanedObjects())
        assertEquals(emptyList<String>(), deadPhotoReferences())
        assertConverged()
    }

    @Test
    fun `MC-15R a repair cancelled before its upload starts is never sent`() = test {
        val anna = syncedPerson("Anna")
        val first = a.newPhoto(byteArrayOf(1))
        val second = a.newPhoto(byteArrayOf(2))
        a.gifts.addGift(giftFor(anna).copy(photoPath = first))
        a.gifts.addGift(giftFor(anna).copy(photoPath = second))
        syncBoth()
        storage.objects.remove(first)
        storage.objects.remove(second)
        storage.calls.clear()
        val transfers = a.database.photoTransferDao()
        // Whichever goes first, the other's transfer is cancelled while it uploads: after the
        // upload step read its list, before the other's call.
        storage.duringUpload = { path -> transfers.deleteUpload(if (path == first) second else first, alice) }

        a.drain()

        assertEquals(1, storage.calls.count { it.startsWith("upload") })
        storage.duringUpload = {}
        a.drain()
        assertEquals("the next drain repairs the other", emptyList<String>(), deadPhotoReferences())
    }

    // ---- sessions ----

    @Test
    fun `MC-17 a device signed out by a revoked session keeps its changes and pushes them after signing in again`() = test {
        val anna = syncedPerson("Anna")
        b.people.updatePerson(anna, "Anna K.", null)
        val added = b.people.addPerson("Béla", null)
        // B's refresh is refused: the SDK drops the session and the app closes the account.
        b.signOut()
        assertEquals(DrainOutcome.NO_OWNER, b.drain())
        assertEquals(2, b.database.syncOperationDao().getAllForOwner(alice).size)

        val cecilia = a.people.addPerson("Cecília", null)
        assertEquals("A is not affected", DrainOutcome.DONE, a.drain())

        val writesBefore = backend.writes.size
        b.signIn("signature-b-2")
        advanceUntilIdle()

        assertEquals(setOf(anna, added.id), backend.writes.drop(writesBefore).map { it.entityId }.toSet())
        assertEquals(2, backend.writes.size - writesBefore)
        assertTrue(backend.writes.drop(writesBefore).all { it.token == b.token })
        assertNotNull(b.people.getPerson(cecilia.id))
        a.drain()
        assertConverged()
        assertNoConflicts()
    }

    @Test
    fun `MC-18 a write refused for an expired token is pushed once the token is refreshed`() = test {
        val anna = b.people.addPerson("Anna", null)
        val expired = b.token
        backend.script += Behavior.Fail(RemoteFailure.UNAUTHENTICATED)
        assertEquals(DrainOutcome.SESSION_UNUSABLE, b.drain())

        b.signIn("signature-b-refreshed")
        advanceUntilIdle()

        assertEquals(listOf(expired, b.token), backend.writes.map { it.token })
        assertEquals(1, backend.ledger.values.count { it.entityId == anna.id })
        a.drain()
        assertConverged()
        assertNoConflicts()
    }

    @Test
    fun `MC-18 a write whose answer was lost as the token expired is settled by the ledger, never sent again`() = test {
        val anna = b.people.addPerson("Anna", null)
        backend.script += Behavior.LoseResponse
        backend.readFailure = RemoteFailure.UNAUTHENTICATED
        assertEquals(DrainOutcome.SESSION_UNUSABLE, b.drain())

        backend.readFailure = null
        b.signIn("signature-b-refreshed")
        advanceUntilIdle()

        assertEquals("one send, one commit", 1, backend.writes.size)
        assertEquals(1, backend.rows.getValue(anna.id).version)
        a.drain()
        assertConverged()
        assertNoConflicts()
    }

    // ---- clocks ----

    @Test
    fun `MC-28 skewed device clocks change no outcome, versions decide and client times are stored as sent`() = test {
        a.clock.instant = BASE_TIME.minus(Duration.ofDays(365))
        b.clock.instant = BASE_TIME.plus(Duration.ofDays(2))
        val anna = syncedPerson("Anna")
        val gift = syncedGift(anna)

        // As MC-02/MC-03, from the device whose clock is behind.
        a.people.updatePerson(anna, "Anna from A", null)
        b.people.updatePerson(anna, "Anna from B", null)
        val losingPerson = b.personFields(anna)
        // As MC-04.
        b.editGift(gift) { it.copy(name = "Red scarf") }
        val losingGift = b.giftFields(gift)
        a.gifts.deleteGift(gift)
        val deletedAt = a.giftFields(gift).deletedAt

        a.drain()
        b.drain()
        a.drain()

        assertEquals("Anna from A", b.people.getPerson(anna)?.name)
        assertNull(b.gifts.getGift(gift))
        assertEquals("A's clock, a year behind", BASE_TIME.minus(Duration.ofDays(365)), deletedAt)
        assertEquals(deletedAt, (backend.rows.getValue(gift).fields as RemoteGiftFields).deletedAt)
        assertConverged()
        assertEquals(
            listOf(
                Conflict(SyncEntityType.PERSON, anna, baseVersion = 1, remoteVersion = 2, losingPerson),
                Conflict(SyncEntityType.GIFT, gift, baseVersion = 1, remoteVersion = 2, losingGift),
            ),
            b.conflicts(),
        )
    }

    // ---- fixtures ----

    /** One device of Alice's: its own database, files, session, clock and sync. */
    private inner class Device(val name: String, val database: GiftiaryDatabase) {
        val clock = MutableClock(BASE_TIME)
        private val filesDir = File(context.filesDir, "device-$name")
        val files = GiftPhotoFiles(
            object : ContextWrapper(context) {
                override fun getFilesDir(): File = this@Device.filesDir
            },
        )
        private val activeOwner = FakeActiveOwner(alice)
        private val auth: Auth = createSupabaseClient("https://example.supabase.co", "publishable-key") {
            install(Auth) {
                sessionManager = MemorySessionManager()
                codeVerifierCache = MemoryCodeVerifierCache()
                autoLoadFromStorage = false
                autoSetupPlatform = false
                alwaysAutoRefresh = false
            }
        }.auth
        private val accounts = RemoteAccounts(auth)
        private val queue = SyncOperationQueue(database.syncOperationDao(), clock)

        // Local writes ask for nothing: each test drains a device when it comes online.
        val people = PersonRepositoryImpl(
            database, database.personDao(), database.occasionDao(), queue, activeOwner, clock, SyncRequester {},
            database.photoTransferDao(), files,
        )
        val ideas = GiftIdeaRepositoryImpl(
            database, database.giftIdeaDao(), database.giftDao(), database.personDao(), database.occasionDao(), queue,
            activeOwner, clock, SyncRequester {}, database.photoTransferDao(), files,
        )
        val gifts = GiftRepositoryImpl(
            database, database.giftDao(), database.personDao(), database.occasionDao(), queue, activeOwner, clock, SyncRequester {},
            database.photoTransferDao(), files,
        )
        val photos = GiftPhotoRepositoryImpl(
            context, files, GiftPhotoProcessor(), CameraCaptures(context, clock), database.photoTransferDao(), storage, accounts,
            activeOwner,
        )
        val puller = SyncPuller(
            database, backend, database.syncOperationDao(), database.personDao(), database.occasionDao(),
            database.giftIdeaDao(), database.giftDao(), database.wishlistDao(), database.wishDao(), activeOwner,
        )
        private val photoSync = GiftPhotoSync(
            database.photoTransferDao(), database.giftDao(), database.giftIdeaDao(), database.personDao(), database.wishDao(),
            database.syncOperationDao(), files, storage, backend, clock,
        )
        private val pusher = SyncPusher(
            database, database.syncOperationDao(), database.personDao(), database.occasionDao(), database.giftIdeaDao(),
            database.giftDao(), database.wishlistDao(), database.wishDao(),
            SyncReconciler(
                database, database.syncOperationDao(), database.personDao(), database.occasionDao(), database.giftIdeaDao(),
                database.giftDao(), database.wishlistDao(), database.wishDao(), database.syncConflictDao(), clock,
            ),
            backend, backend, clock,
        )
        private val runner = SyncRunner(
            database.syncOperationDao(),
            SyncDependencies(
                database.personDao(), database.occasionDao(), database.giftIdeaDao(), database.giftDao(), database.wishlistDao(),
                database.wishDao(),
            ),
            pusher, activeOwner, photoSync,
        )
        private val coordinator = ForegroundSyncCoordinator(activeOwner, accounts, runner, puller, FakeSyncScheduler(), photoSync, appScope)

        /** The access token the device holds now. */
        val token: String get() = checkNotNull(auth.currentSessionOrNull()).accessToken

        fun account() = accounts.capture(alice)

        suspend fun start() {
            signIn("signature-$name")
            coordinator.start()
        }

        /** A new session, e.g. after a refresh, and the account open again. */
        suspend fun signIn(secret: String) {
            val session = UserSession(
                accessToken = token(alice, secret),
                refreshToken = "refresh-$secret",
                expiresIn = 3600,
                tokenType = "bearer",
                user = UserInfo(aud = "authenticated", id = alice.toString()),
            )
            auth.importSession(session, autoRefresh = false, source = SessionSource.Storage)
            activeOwner.ownerId.value = alice
        }

        suspend fun signOut() {
            auth.clearSession()
            activeOwner.ownerId.value = null
        }

        /** The device comes online: a push and a pull, as on returning to the foreground. */
        suspend fun drain(): DrainOutcome = coordinator.syncAndAwait(full = true)

        suspend fun editGift(id: UUID, change: (GiftDetails) -> GiftDetails) {
            val gift = database.giftDao().findById(id, alice)!!
            val details = GiftDetails(
                gift.direction, gift.giverPersonId, gift.recipientPersonId, gift.occasionId, gift.name, gift.givenAt, price = null,
                productUrl = gift.productUrl, note = gift.note, photoPath = gift.photoPath,
            )
            gifts.updateGift(id, change(details))
        }

        fun newPhoto(bytes: ByteArray): String = files.newPath(alice).also { files.write(it, bytes) }

        /** Makes the file look two days old to this device's clock. */
        fun age(path: String) {
            File(filesDir, "${GiftPhotoFiles.DIRECTORY}/$path").setLastModified(clock.millis() - Duration.ofDays(2).toMillis())
        }

        suspend fun personFields(id: UUID) = database.personDao().findById(id, alice)!!.toRemoteFields()

        suspend fun ideaFields(id: UUID) = database.giftIdeaDao().findById(id, alice)!!.toRemoteFields()

        suspend fun giftFields(id: UUID) = database.giftDao().findById(id, alice)!!.toRemoteFields()

        /** The device's copy of a backend row: its version and the fields it would send. */
        suspend fun copyOf(id: UUID, like: Any): Pair<Long, Any>? = when (like) {
            is RemotePersonFields -> database.personDao().findById(id, alice)?.let { it.version to it.toRemoteFields() }
            is RemoteGiftIdeaFields -> database.giftIdeaDao().findById(id, alice)?.let { it.version to it.toRemoteFields() }
            is RemoteGiftFields -> database.giftDao().findById(id, alice)?.let { it.version to it.toRemoteFields() }
            else -> error("No such rows in these scenarios: $like")
        }

        /** Rows this device believes the backend has. */
        fun syncedRows(): Int = SYNCED_TABLES.sumOf { table ->
            database.openHelper.readableDatabase
                .query("SELECT COUNT(*) FROM $table WHERE ownerUserId = ? AND remoteState = 'SYNCED'", arrayOf<Any>(alice.toString()))
                .use { it.moveToFirst(); it.getInt(0) }
        }

        suspend fun pendingDeletions(): List<String> =
            database.photoTransferDao().getAll(alice, PhotoTransferKind.DELETE).map { it.path }

        suspend fun conflicts(): List<Conflict> =
            database.syncConflictDao().getUnseen(alice).map { it.toConflict() }.sortedBy { it.type }
    }

    /** A conflict as the app keeps it, its local snapshot decoded. */
    private data class Conflict(val type: SyncEntityType, val entityId: UUID, val baseVersion: Long, val remoteVersion: Long, val snapshot: Any)

    private fun SyncConflictEntity.toConflict() = Conflict(
        entityType, entityId, baseVersion, remoteVersion,
        when (entityType) {
            SyncEntityType.PERSON -> Json.decodeFromString(RemotePersonFields.serializer(), localSnapshotJson)
            SyncEntityType.GIFT_IDEA -> Json.decodeFromString(RemoteGiftIdeaFields.serializer(), localSnapshotJson)
            SyncEntityType.GIFT -> Json.decodeFromString(RemoteGiftFields.serializer(), localSnapshotJson)
            else -> error("No such conflicts in these scenarios: $entityType")
        },
    )

    /** Both devices hold exactly the backend's rows, at its versions, and have nothing queued. */
    private suspend fun assertConverged() {
        val rows = synchronized(backend.rows) { backend.rows.toMap() }
        for (device in listOf(a, b)) {
            assertEquals("${device.name}'s queue", emptyList<Any>(), device.database.syncOperationDao().getAllForOwner(alice))
            for ((id, row) in rows) {
                assertEquals("${device.name}'s copy of $id", row.version to row.fields, device.copyOf(id, row.fields))
            }
            assertEquals("${device.name} holds no synced row the backend lacks", rows.size, device.syncedRows())
        }
    }

    private suspend fun assertNoConflicts() {
        assertEquals(emptyList<Conflict>(), a.conflicts())
        assertEquals(emptyList<Conflict>(), b.conflicts())
    }

    /** Photo paths backend rows name that Storage does not have. */
    private fun deadPhotoReferences(): List<String> = photoPaths().filter { it !in storage.objects }

    /** Objects in Storage that no backend row names. */
    private fun orphanedObjects(): List<String> = storage.objects.keys.filter { it !in photoPaths() }

    private fun photoPaths(): Set<String> = synchronized(backend.rows) {
        backend.rows.values.mapNotNull { row ->
            when (val fields = row.fields) {
                is RemoteGiftFields -> fields.photoPath
                is RemoteGiftIdeaFields -> fields.photoPath
                is RemotePersonFields -> fields.photoPath
                else -> null
            }
        }.toSet()
    }

    /** A person made on A, which both devices have pulled. */
    private suspend fun syncedPerson(name: String): UUID = a.people.addPerson(name, null).id.also { syncBoth() }

    private suspend fun syncedGift(person: UUID): UUID = a.gifts.addGift(giftFor(person)).id.also { syncBoth() }

    /** A gift of [person] with a photo, which both devices have pulled; B has not loaded the photo. */
    private suspend fun syncedGiftWithPhoto(person: UUID): Pair<UUID, String> {
        val photo = a.newPhoto(byteArrayOf(1))
        val gift = a.gifts.addGift(giftFor(person).copy(photoPath = photo)).id
        syncBoth()
        assertEquals(setOf(photo), storage.objects.keys)
        return gift to photo
    }

    private suspend fun syncBoth() {
        assertEquals(DrainOutcome.DONE, a.drain())
        assertEquals(DrainOutcome.DONE, b.drain())
    }

    private fun giftFor(person: UUID) = GiftDetails(
        direction = GiftDirection.GIVEN, giverPersonId = null, recipientPersonId = person, occasionId = null, name = "Scarf",
        givenAt = LocalDate.of(2026, 5, 12), price = null, productUrl = null, note = null,
    )

    private fun ideaFor(person: UUID) = GiftIdeaDetails(
        recipientPersonId = person, occasionId = null, name = "Scarf", status = GiftIdeaStatus.IDEA,
        estimatedPrice = null, actualPrice = null, productUrl = null, note = null,
    )

    private fun newDatabase(): GiftiaryDatabase =
        Room.inMemoryDatabaseBuilder(context, GiftiaryDatabase::class.java)
            // Room work runs on the test scheduler, which runs on the test's (main) thread.
            .setQueryCoroutineContext(dispatcher)
            .allowMainThreadQueries()
            .build()

    private fun test(body: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try {
            a.start()
            b.start()
            advanceUntilIdle()
            body()
        } finally {
            appScope.cancel()
        }
    }

    private companion object {
        val BASE_TIME: Instant = Instant.parse("2026-10-11T12:00:00.123Z")
        val SYNCED_TABLES = listOf("person", "occasion", "gift_idea", "gift", "wishlist", "wish")
    }
}
