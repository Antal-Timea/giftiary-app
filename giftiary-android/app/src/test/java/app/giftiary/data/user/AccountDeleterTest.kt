package app.giftiary.data.user

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.giftiary.data.local.GiftiaryDatabase
import app.giftiary.data.photos.GiftPhotoFiles
import app.giftiary.data.reminders.DeviceNotificationAccess
import app.giftiary.data.reminders.ReminderNotifier
import app.giftiary.data.reminders.ReminderPreferences
import app.giftiary.data.reminders.ReminderSignOut
import app.giftiary.data.remote.RemoteFailure
import app.giftiary.domain.model.AuthState
import app.giftiary.domain.model.AuthUser
import app.giftiary.domain.model.OccasionType
import app.giftiary.domain.model.UpcomingOccasion
import app.giftiary.domain.repository.AccountDeletionException
import app.giftiary.domain.repository.AccountDeletionFailure
import app.giftiary.domain.repository.AccountDeletionState
import app.giftiary.domain.repository.OccasionDetails
import app.giftiary.domain.repository.OwnerSessionState
import app.giftiary.testing.ACCOUNT_TABLES
import app.giftiary.testing.FailingCommitPreferences
import app.giftiary.testing.FakeAccountDeletionRemote
import app.giftiary.testing.FakeAccountDeletionRemote.Request
import app.giftiary.testing.FakeAuthRepository
import app.giftiary.testing.FakeRecoveryGate
import app.giftiary.testing.FakeReminderScheduler
import app.giftiary.testing.FakeSyncScheduler
import app.giftiary.testing.occasion
import app.giftiary.testing.rowsOf
import app.giftiary.testing.seedAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.LocalDate
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AccountDeleterTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val alice = AuthUser(UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"), "alice@example.com")
    private val bob = AuthUser(UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"), "bob@example.com")

    private val auth = FakeAuthRepository()
    private val remote = FakeAccountDeletionRemote()
    private val syncScheduler = FakeSyncScheduler()
    private val reminderScheduler = FakeReminderScheduler()
    private val notifier = ReminderNotifier(context, DeviceNotificationAccess(context))
    private val reminderPreferences = ReminderPreferences(context)
    private val preferences = FailingCommitPreferences(context.getSharedPreferences("giftiary_account_deletion", Context.MODE_PRIVATE))
    private val marker = AccountDeletionMarker(preferences)
    private val deviceProofs = DeviceProofs(context)
    private lateinit var database: GiftiaryDatabase

    private val everyTable = ACCOUNT_TABLES.associateWith { 1 }
    private val noRows = ACCOUNT_TABLES.associateWith { 0 }

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(context, GiftiaryDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    /** A fresh process: the session and the deleter, built and started as the Application does. */
    private fun TestScope.startProcess(): Pair<OwnerSession, AccountDeleter> {
        // Supervised, as the application's scope is: a failed deletion fails its caller, not the scope.
        val scope = CoroutineScope(
            backgroundScope.coroutineContext + SupervisorJob(backgroundScope.coroutineContext[Job]) + UnconfinedTestDispatcher(testScheduler),
        )
        val reminderSignOut = ReminderSignOut(reminderScheduler, notifier)
        val session = OwnerSession(auth, syncScheduler, reminderSignOut, FakeRecoveryGate(), marker, scope)
        val purge = LocalAccountPurge(
            auth, database.accountDataDao(), syncScheduler, reminderSignOut, reminderPreferences, notifier, photoFiles, deviceProofs,
        )
        val deleter = AccountDeleter(session, auth, remote, marker, purge, scope)
        session.start()
        deleter.start()
        return session to deleter
    }

    private val photoFiles by lazy { GiftPhotoFiles(context) }
    private val alicesPhoto by lazy { photoFiles.newPath(alice.id) }
    private val bobsPhoto by lazy { photoFiles.newPath(bob.id) }

    private suspend fun seedAliceAndBob() {
        database.seedAccount(alice.id)
        database.seedAccount(bob.id)
        photoFiles.write(alicesPhoto, byteArrayOf(1))
        photoFiles.write(bobsPhoto, byteArrayOf(2))
        reminderPreferences.setEnabled(alice.id, true)
        reminderPreferences.setLastDigest(alice.id, LocalDate.of(2026, 10, 20))
        reminderPreferences.setEnabled(bob.id, true)
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notifier.post(alice.id, listOf(digestEntry()))
    }

    // ---- deleting from the app ----

    @Test
    fun `the request's secret is on disk before anything is sent, and the server is asked while the account is in place`() = runTest {
        seedAliceAndBob()
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()
        val secrets = mutableListOf<String?>()
        remote.onCall = { call ->
            secrets += marker.secret()
            assertEquals(alice.id, marker.owner())
            assertTrue(marker.secret().orEmpty().matches(Regex("[0-9a-f]{64}")))
            assertEquals("$call: the deletion is marked sent before it leaves, and only then", call == "delete", marker.isSent())
            assertEquals(alice.id, session.ownerId.value)
            assertEquals(everyTable, database.rowsOf(alice.id))
            assertEquals(0, auth.clearLocalSessionCalls)
            assertTrue(syncScheduler.calls.isEmpty())
        }

        deleter.deleteAccount()

        assertEquals(listOf("prepare", "delete"), remote.calls)
        val secret = secrets.distinct().single()!!
        assertEquals(listOf(alice.id to DeviceProofs.hashOf(secret)), remote.prepared)
        assertEquals(listOf(alice.id to secret), remote.deletions)
        assertTrue(remote.questions.isEmpty())
    }

    @Test
    fun `each deletion goes by a new request`() = runTest {
        val secrets = mutableSetOf<String>()
        repeat(3) {
            auth.state.value = AuthState.SignedIn(alice)
            remote.deleteFailure = RemoteFailure.SERVER
            val (_, deleter) = startProcess()
            runCatching { deleter.deleteAccount() }
            secrets += remote.deletions.last().second
        }
        assertEquals(3, secrets.size)
    }

    @Test
    fun `after the server deleted it, the account is closed and removed from this device`() = runTest {
        seedAliceAndBob()
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()
        auth.onClearLocalSession = {
            // The session goes after everything else, and the marker only after the session.
            assertNull(session.ownerId.value)
            assertEquals(noRows, database.rowsOf(alice.id))
            assertEquals(alice.id, marker.owner())
        }

        deleter.deleteAccount()

        assertNull(session.ownerId.value)
        session.awaitState(OwnerSessionState.SignedOut)
        assertTrue(FakeSyncScheduler.CANCEL in syncScheduler.calls)
        assertTrue(FakeReminderScheduler.CANCEL in reminderScheduler.calls)
        assertTrue("the digest naming Alice's people is gone", activeDigests().isEmpty())
        assertFalse(reminderPreferences.isEnabled(alice.id))
        assertNull(reminderPreferences.lastDigest(alice.id))
        assertEquals(noRows, database.rowsOf(alice.id))
        assertFalse("Alice's photos are gone from this device", photoFiles.exists(alicesPhoto))
        assertEquals(1, auth.clearLocalSessionCalls)
        assertEquals("no network sign-out is needed", 0, auth.signOutCalls)
        assertNull(marker.owner())
        assertNull(marker.secret())
        assertEquals(AccountDeletionState.Deleted, deleter.state.value)
        assertEquals(setOf(alice.id), remote.deletedAccounts)

        // Another account on this device keeps everything.
        assertEquals(everyTable, database.rowsOf(bob.id))
        assertTrue(reminderPreferences.isEnabled(bob.id))
        assertTrue(photoFiles.exists(bobsPhoto))
    }

    @Test
    fun `the account is closed before anything of it is deleted`() = runTest {
        database.seedAccount(alice.id)
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()
        val owners = mutableListOf<UUID?>()
        remote.onCall = { if (it == "delete") owners += session.ownerId.value }
        auth.onClearLocalSession = { owners += session.ownerId.value }

        deleter.deleteAccount()

        assertEquals(listOf(alice.id, null), owners)
    }

    @Test
    fun `a failed preparation changes nothing, whatever the failure, and the deletion is never sent`() = runTest {
        val failures = listOf(
            RemoteFailure.NETWORK, RemoteFailure.SERVER, RemoteFailure.FORBIDDEN, RemoteFailure.UNAUTHENTICATED, RemoteFailure.ACCOUNT_MISMATCH,
        )
        for (failure in failures) {
            database.seedAccount(alice.id)
            auth.state.value = AuthState.SignedIn(alice)
            val (session, deleter) = startProcess()
            remote.prepareFailure = failure

            val thrown = runCatching { deleter.deleteAccount() }.exceptionOrNull()

            assertEquals(AccountDeletionFailure.SERVER, (thrown as AccountDeletionException).failure)
            assertEquals("$failure: only the preparation was sent", listOf("prepare"), remote.calls)
            assertNull("$failure: nothing is left to finish", marker.owner())
            assertNull(marker.secret())
            assertEquals(alice.id, session.ownerId.value)
            assertEquals(OwnerSessionState.Ready(alice), session.state.value)
            assertEquals(everyTable, database.rowsOf(alice.id))
            assertEquals(0, auth.clearLocalSessionCalls)
            assertTrue(syncScheduler.calls.isEmpty())
            assertEquals(AccountDeletionState.Idle, deleter.state.value)
            database.accountDataDao().purge(alice.id)
            remote.calls.clear()
        }
    }

    @Test
    fun `a failed deletion that committed anyway is learned from the request's outcome`() = runTest {
        // 5xx and lost answers alike: the transaction may have committed before the answer was lost.
        for (failure in listOf(RemoteFailure.SERVER, RemoteFailure.NETWORK, RemoteFailure.UNAUTHENTICATED, RemoteFailure.FORBIDDEN)) {
            database.seedAccount(alice.id)
            auth.state.value = AuthState.SignedIn(alice)
            val (session, deleter) = startProcess()
            remote.deleteFailure = failure
            remote.deleteCommitsAnyway = true

            deleter.deleteAccount()

            assertEquals("$failure", AccountDeletionState.Deleted, deleter.state.value)
            assertEquals(listOf("prepare", "delete", "outcome"), remote.calls)
            assertEquals(remote.deletions.single().second, remote.questions.single())
            assertEquals(noRows, database.rowsOf(alice.id))
            assertNull(marker.owner())
            session.awaitState(OwnerSessionState.SignedOut)
            remote.calls.clear()
            remote.deletions.clear()
            remote.questions.clear()
            auth.clearLocalSessionCalls = 0
        }
    }

    @Test
    fun `a failed deletion the outcome says did not happen changes nothing on this device`() = runTest {
        for (failure in listOf(RemoteFailure.SERVER, RemoteFailure.NETWORK, RemoteFailure.FORBIDDEN, RemoteFailure.UNAUTHENTICATED)) {
            database.seedAccount(alice.id)
            auth.state.value = AuthState.SignedIn(alice)
            val (session, deleter) = startProcess()
            remote.deleteFailure = failure

            val thrown = runCatching { deleter.deleteAccount() }.exceptionOrNull()

            assertEquals("$failure", AccountDeletionFailure.SERVER, (thrown as AccountDeletionException).failure)
            assertEquals(listOf("prepare", "delete", "outcome"), remote.calls)
            assertEquals("the question settled the request for good", Request.NOT_DELETED, remote.request(remote.questions.single()))
            assertNull(marker.owner())
            assertEquals(alice.id, session.ownerId.value)
            assertEquals(OwnerSessionState.Ready(alice), session.state.value)
            assertEquals(everyTable, database.rowsOf(alice.id))
            assertEquals(0, auth.clearLocalSessionCalls)
            assertTrue(syncScheduler.calls.isEmpty())
            assertEquals(AccountDeletionState.Idle, deleter.state.value)
            database.accountDataDao().purge(alice.id)
            remote.calls.clear()
            remote.questions.clear()
        }
    }

    @Test
    fun `a failed deletion without an outcome keeps the account closed and its data, and a retry asks again`() = runTest {
        database.seedAccount(alice.id)
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()
        remote.deleteFailure = RemoteFailure.NETWORK
        remote.deleteCommitsAnyway = true
        remote.outcomeFailure = RemoteFailure.NETWORK

        deleter.deleteAccount()

        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNCONFIRMED), deleter.state.value)
        assertEquals("asked once", listOf("prepare", "delete", "outcome"), remote.calls)
        assertEquals(alice.id, marker.owner())
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertNull(session.ownerId.value)
        assertEquals(OwnerSessionState.Restoring, session.state.value)
        assertEquals(0, auth.clearLocalSessionCalls)

        // Back online, a retry asks about the request, and never sends the deletion again.
        remote.outcomeFailure = null
        deleter.retry()
        deleter.awaitState(AccountDeletionState.Deleted)
        assertEquals(listOf("prepare", "delete", "outcome", "outcome"), remote.calls)
        assertEquals(noRows, database.rowsOf(alice.id))
        assertNull(marker.owner())
    }

    @Test
    fun `an unknown request proves nothing either way`() = runTest {
        database.seedAccount(alice.id)
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()
        remote.deleteFailure = RemoteFailure.NETWORK
        remote.onCall = { if (it == "delete") remote.forget(marker.secret()!!) }

        deleter.deleteAccount()

        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNVERIFIABLE), deleter.state.value)
        assertEquals(alice.id, marker.owner())
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertNull(session.ownerId.value)

        deleter.retry()
        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNVERIFIABLE), deleter.state.value)
        assertEquals(listOf("prepare", "delete", "outcome", "outcome"), remote.calls)
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertEquals(0, auth.clearLocalSessionCalls)
    }

    @Test
    fun `losing the session while a deletion is unconfirmed asks about the request again`() = runTest {
        database.seedAccount(alice.id)
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()
        remote.deleteFailure = RemoteFailure.NETWORK
        remote.deleteCommitsAnyway = true
        remote.outcomeFailure = RemoteFailure.NETWORK
        deleter.deleteAccount()
        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNCONFIRMED), deleter.state.value)

        remote.outcomeFailure = null
        auth.state.value = AuthState.SignedOut
        deleter.awaitState(AccountDeletionState.Deleted)

        assertEquals(listOf("prepare", "delete", "outcome", "outcome"), remote.calls)
        assertEquals(noRows, database.rowsOf(alice.id))
        assertEquals(OwnerSessionState.SignedOut, session.state.value)
    }

    @Test
    fun `asking again while a deletion runs sends no second request`() = runTest {
        database.seedAccount(alice.id)
        auth.state.value = AuthState.SignedIn(alice)
        val (_, deleter) = startProcess()
        val gate = CompletableDeferred<Unit>()
        remote.gate = gate
        val reachedServer = CompletableDeferred<Unit>()
        remote.onCall = { if (it == "delete") reachedServer.complete(Unit) }

        val first = async { deleter.deleteAccount() }
        // The first deletion now waits at the server and cannot finish until the gate opens.
        reachedServer.await()
        // Undispatched: the second request is inside deleteAccount() and waiting before this returns.
        val second = async(start = CoroutineStart.UNDISPATCHED) { deleter.deleteAccount() }
        assertFalse(second.isCompleted)
        gate.complete(Unit)
        first.await()
        second.await()

        assertEquals(listOf("prepare", "delete"), remote.calls)
        assertEquals(1, auth.clearLocalSessionCalls)
    }

    @Test
    fun `without an open account nothing is sent`() = runTest {
        auth.state.value = AuthState.SignedOut
        val (_, deleter) = startProcess()

        try {
            deleter.deleteAccount()
            fail("expected a failure")
        } catch (e: AccountDeletionException) {
            assertEquals(AccountDeletionFailure.SERVER, e.failure)
        }
        assertTrue(remote.calls.isEmpty())
        assertNull(marker.owner())
    }

    // ---- finishing after the app stopped ----

    @Test
    fun `stopped before the deletion was sent, the next start opens the account again without asking`() = runTest {
        database.seedAccount(alice.id)
        auth.state.value = AuthState.SignedIn(alice)
        // The previous process died once the secret was on disk, before or while preparing.
        marker.set(alice.id, DeviceProofs.newSecret())

        val (session, deleter) = startProcess()

        assertEquals(AccountDeletionState.NotDeleted, deleter.state.value)
        assertTrue(remote.calls.isEmpty())
        assertNull(marker.owner())
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertEquals(OwnerSessionState.Ready(alice), session.state.value)
    }

    @Test
    fun `a deletion that committed is finished on the next start by its outcome, without a session`() = runTest {
        database.seedAccount(alice.id)
        database.seedAccount(bob.id)
        val secret = deletionLeftBy(previousProcess = alice.id, committed = true)
        auth.state.value = AuthState.SignedOut

        val (session, deleter) = startProcess()
        deleter.awaitState(AccountDeletionState.Deleted)

        assertEquals(listOf("outcome"), remote.calls)
        assertEquals(listOf(secret), remote.questions)
        assertEquals(noRows, database.rowsOf(alice.id))
        assertEquals(everyTable, database.rowsOf(bob.id))
        assertNull(marker.owner())
        assertEquals(OwnerSessionState.SignedOut, session.state.value)
    }

    @Test
    fun `a deletion that did not commit opens the account again on the next start`() = runTest {
        database.seedAccount(alice.id)
        val secret = deletionLeftBy(previousProcess = alice.id, committed = false)
        auth.state.value = AuthState.SignedIn(alice)

        val (session, deleter) = startProcess()

        assertEquals(AccountDeletionState.NotDeleted, deleter.state.value)
        assertEquals("the deletion is never sent again", listOf("outcome"), remote.calls)
        assertEquals(Request.NOT_DELETED, remote.request(secret))
        assertNull(marker.owner())
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertEquals(0, auth.clearLocalSessionCalls)
        assertEquals(OwnerSessionState.Ready(alice), session.state.value)

        deleter.onResultShown()
        assertEquals(AccountDeletionState.Idle, deleter.state.value)
    }

    @Test
    fun `not deleted and signed out, the data stays and signing in opens the account`() = runTest {
        database.seedAccount(alice.id)
        deletionLeftBy(previousProcess = alice.id, committed = false)
        auth.state.value = AuthState.SignedOut

        val (session, deleter) = startProcess()

        assertEquals(AccountDeletionState.NotDeleted, deleter.state.value)
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertEquals(OwnerSessionState.SignedOut, session.state.value)
        auth.state.value = AuthState.SignedIn(alice)
        assertEquals(OwnerSessionState.Ready(alice), session.state.value)
    }

    @Test
    fun `on the next start an unanswered question keeps the account closed until a retry learns the outcome`() = runTest {
        database.seedAccount(alice.id)
        deletionLeftBy(previousProcess = alice.id, committed = true)
        remote.outcomeFailure = RemoteFailure.SERVER
        auth.state.value = AuthState.SignedIn(alice)

        val (session, deleter) = startProcess()

        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNCONFIRMED), deleter.state.value)
        assertEquals(alice.id, marker.owner())
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertEquals(0, auth.clearLocalSessionCalls)
        assertNull("never opened while its deletion is unsettled", session.ownerId.value)
        assertEquals(OwnerSessionState.Restoring, session.state.value)

        remote.outcomeFailure = null
        deleter.retry()
        deleter.awaitState(AccountDeletionState.Deleted)
        assertEquals("the deletion is never sent again", listOf("outcome", "outcome"), remote.calls)
        assertEquals(noRows, database.rowsOf(alice.id))
        assertNull(marker.owner())
    }

    @Test
    fun `on the next start an unknown request keeps the account closed and its data`() = runTest {
        database.seedAccount(alice.id)
        val secret = deletionLeftBy(previousProcess = alice.id, committed = true)
        remote.forget(secret)
        auth.state.value = AuthState.SignedIn(alice)

        val (session, deleter) = startProcess()

        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNVERIFIABLE), deleter.state.value)
        assertEquals(listOf("outcome"), remote.calls)
        assertEquals(alice.id, marker.owner())
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertEquals(0, auth.clearLocalSessionCalls)
        assertNull(session.ownerId.value)
    }

    @Test
    fun `a deletion started by an older version is never sent again nor guessed`() = runTest {
        database.seedAccount(alice.id)
        // What an older version wrote: the owner, with no request secret.
        context.getSharedPreferences("giftiary_account_deletion", Context.MODE_PRIVATE).edit().putString("owner", alice.id.toString()).commit()
        auth.state.value = AuthState.SignedIn(alice)

        val (session, deleter) = startProcess()
        deleter.retry()
        auth.state.value = AuthState.SignedOut
        auth.state.value = AuthState.SignedIn(alice)

        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNVERIFIABLE), deleter.state.value)
        assertTrue(remote.calls.isEmpty())
        assertEquals(alice.id, marker.owner())
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertNull(session.ownerId.value)
        assertEquals(0, auth.clearLocalSessionCalls)
    }

    @Test
    fun `a confirmed deletion cut short on this device finishes without asking the server again`() = runTest {
        database.seedAccount(alice.id)
        auth.state.value = AuthState.SignedIn(alice)
        var failClear = true
        auth.onClearLocalSession = { if (failClear) error("disk full") }
        val (_, deleter) = startProcess()

        deleter.deleteAccount()
        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.SERVER), deleter.state.value)
        assertTrue(marker.isConfirmed())

        failClear = false
        deleter.retry()
        deleter.awaitState(AccountDeletionState.Deleted)

        assertEquals(listOf("prepare", "delete"), remote.calls)
        assertNull(marker.owner())
    }

    @Test
    fun `another account signed in meanwhile keeps its session, sync and reminders`() = runTest {
        database.seedAccount(alice.id)
        database.seedAccount(bob.id)
        deletionLeftBy(previousProcess = alice.id, committed = true)
        auth.state.value = AuthState.SignedIn(bob)

        val (session, deleter) = startProcess()
        deleter.awaitState(AccountDeletionState.Deleted)

        assertEquals("only the question, asked as nobody", listOf("outcome"), remote.calls)
        assertEquals(noRows, database.rowsOf(alice.id))
        assertEquals(everyTable, database.rowsOf(bob.id))
        assertEquals(bob.id, session.ownerId.value)
        assertEquals("Bob stays signed in", 0, auth.clearLocalSessionCalls)
        assertFalse("and keeps his sync", FakeSyncScheduler.CANCEL in syncScheduler.calls)
        assertFalse("and his reminders", FakeReminderScheduler.CANCEL in reminderScheduler.calls)
    }

    // ---- the marker not reaching the disk ----

    @Test
    fun `a marker that did not reach the disk sends nothing and changes nothing`() = runTest {
        database.seedAccount(alice.id)
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()
        preferences.fails = { "secret" in it }

        val thrown = runCatching { deleter.deleteAccount() }.exceptionOrNull()

        assertEquals(AccountDeletionFailure.SERVER, (thrown as AccountDeletionException).failure)
        assertTrue(remote.calls.isEmpty())
        assertNull(marker.owner())
        assertEquals(OwnerSessionState.Ready(alice), session.state.value)
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertEquals(AccountDeletionState.Idle, deleter.state.value)
    }

    @Test
    fun `a sent mark that did not reach the disk never sends the deletion`() = runTest {
        database.seedAccount(alice.id)
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()
        preferences.fails = { "sent" in it && "secret" !in it }

        val thrown = runCatching { deleter.deleteAccount() }.exceptionOrNull()

        assertEquals(AccountDeletionFailure.SERVER, (thrown as AccountDeletionException).failure)
        assertEquals("only the preparation, which deletes nothing", listOf("prepare"), remote.calls)
        assertNull(marker.owner())
        assertEquals(OwnerSessionState.Ready(alice), session.state.value)
        assertEquals(everyTable, database.rowsOf(alice.id))
    }

    @Test
    fun `a confirmation that did not reach the disk still finishes, as the outcome can be asked again`() = runTest {
        database.seedAccount(alice.id)
        auth.state.value = AuthState.SignedIn(alice)
        val (_, deleter) = startProcess()
        preferences.fails = { "confirmed" in it && "owner" !in it }

        deleter.deleteAccount()

        assertEquals(AccountDeletionState.Deleted, deleter.state.value)
        assertEquals(noRows, database.rowsOf(alice.id))
    }

    @Test
    fun `a marker a failed clear left after the deletion only runs the purge again`() = runTest {
        database.seedAccount(bob.id)
        // Alice's data is already gone; her marker stayed on disk.
        deletionLeftBy(previousProcess = alice.id, committed = true)
        marker.confirm()
        auth.state.value = AuthState.SignedIn(bob)

        val (session, deleter) = startProcess()
        deleter.awaitState(AccountDeletionState.Deleted)

        assertTrue(remote.calls.isEmpty())
        assertNull(marker.owner())
        assertEquals(everyTable, database.rowsOf(bob.id))
        assertEquals(bob.id, session.ownerId.value)
    }

    // ---- signing in again when the server cannot tell ----

    @Test
    fun `signing in again after an unknown request opens the account with its data, and deletes nothing`() = runTest {
        database.seedAccount(alice.id)
        val secret = deletionLeftBy(previousProcess = alice.id, committed = true)
        remote.forget(secret)
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()
        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNVERIFIABLE), deleter.state.value)

        deleter.signInAgain()

        assertEquals(AccountDeletionState.AwaitingSignIn, deleter.state.value)
        assertEquals("the old session is removed from this device", 1, auth.clearLocalSessionCalls)
        assertEquals(OwnerSessionState.SignedOut, session.state.value)
        assertEquals(alice.id, marker.owner())
        assertEquals(everyTable, database.rowsOf(alice.id))

        // The user signs in again: only an existing account can.
        auth.state.value = AuthState.SignedIn(alice)

        assertEquals(AccountDeletionState.NotDeleted, deleter.state.value)
        assertNull(marker.owner())
        assertEquals(OwnerSessionState.Ready(alice), session.state.value)
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertEquals("no request but the one question", listOf("outcome"), remote.calls)
        assertTrue(syncScheduler.calls.none { it == FakeSyncScheduler.CANCEL })
    }

    @Test
    fun `a deletion by an older version is settled by signing in again, never by its old session`() = runTest {
        database.seedAccount(alice.id)
        context.getSharedPreferences("giftiary_account_deletion", Context.MODE_PRIVATE).edit().putString("owner", alice.id.toString()).commit()
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()

        deleter.signInAgain()
        // Still signed out: a failed sign-in changes nothing.
        assertEquals(AccountDeletionState.AwaitingSignIn, deleter.state.value)
        assertEquals(everyTable, database.rowsOf(alice.id))
        auth.state.value = AuthState.SignedIn(alice)

        assertEquals(AccountDeletionState.NotDeleted, deleter.state.value)
        assertEquals(OwnerSessionState.Ready(alice), session.state.value)
        assertTrue(remote.calls.isEmpty())
    }

    @Test
    fun `signing in again is only offered when the server cannot tell`() = runTest {
        database.seedAccount(alice.id)
        deletionLeftBy(previousProcess = alice.id, committed = true)
        remote.outcomeFailure = RemoteFailure.NETWORK
        auth.state.value = AuthState.SignedIn(alice)
        val (_, deleter) = startProcess()
        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNCONFIRMED), deleter.state.value)

        deleter.signInAgain()

        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNCONFIRMED), deleter.state.value)
        assertEquals(0, auth.clearLocalSessionCalls)
        assertFalse(marker.isAwaitingSignIn())
    }

    @Test
    fun `if the old session cannot be removed, nothing changes`() = runTest {
        database.seedAccount(alice.id)
        context.getSharedPreferences("giftiary_account_deletion", Context.MODE_PRIVATE).edit().putString("owner", alice.id.toString()).commit()
        auth.state.value = AuthState.SignedIn(alice)
        auth.onClearLocalSession = { error("disk full") }
        val (session, deleter) = startProcess()

        deleter.signInAgain()

        assertEquals(AccountDeletionState.FinishFailed(AccountDeletionFailure.UNVERIFIABLE), deleter.state.value)
        assertFalse(marker.isAwaitingSignIn())
        assertNull(session.ownerId.value)
        assertEquals(alice.id, marker.owner())
    }

    @Test
    fun `waiting for the sign-in survives a restart`() = runTest {
        database.seedAccount(alice.id)
        context.getSharedPreferences("giftiary_account_deletion", Context.MODE_PRIVATE).edit()
            .putString("owner", alice.id.toString()).putBoolean("awaiting_sign_in", true).commit()
        auth.state.value = AuthState.SignedOut
        val (_, waiting) = startProcess()
        assertEquals(AccountDeletionState.AwaitingSignIn, waiting.state.value)
        assertTrue(remote.calls.isEmpty())
    }

    @Test
    fun `a session at the start after waiting for the sign-in opens the account`() = runTest {
        database.seedAccount(alice.id)
        context.getSharedPreferences("giftiary_account_deletion", Context.MODE_PRIVATE).edit()
            .putString("owner", alice.id.toString()).putBoolean("awaiting_sign_in", true).commit()
        // The old session was gone before the mark was written, so a session at the next start is
        // the one the user signed in to; the process stopped before it was handled.
        auth.state.value = AuthState.SignedIn(alice)
        val (session, deleter) = startProcess()

        assertEquals(AccountDeletionState.NotDeleted, deleter.state.value)
        assertEquals(OwnerSessionState.Ready(alice), session.state.value)
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertTrue(remote.calls.isEmpty())
    }

    @Test
    fun `another account signed in meanwhile opens, and cannot start a deletion over the unsettled one`() = runTest {
        database.seedAccount(alice.id)
        database.seedAccount(bob.id)
        context.getSharedPreferences("giftiary_account_deletion", Context.MODE_PRIVATE).edit()
            .putString("owner", alice.id.toString()).putBoolean("awaiting_sign_in", true).commit()
        auth.state.value = AuthState.SignedIn(bob)
        val (session, deleter) = startProcess()

        assertEquals(AccountDeletionState.AwaitingSignIn, deleter.state.value)
        assertEquals(OwnerSessionState.Ready(bob), session.state.value)
        val thrown = runCatching { deleter.deleteAccount() }.exceptionOrNull()
        assertEquals(AccountDeletionFailure.SERVER, (thrown as AccountDeletionException).failure)
        assertTrue(remote.calls.isEmpty())
        assertEquals(alice.id, marker.owner())
        assertEquals(everyTable, database.rowsOf(alice.id))
        assertEquals(everyTable, database.rowsOf(bob.id))
    }

    @Test
    fun `the message is shown once`() = runTest {
        auth.state.value = AuthState.SignedIn(alice)
        val (_, deleter) = startProcess()
        deleter.deleteAccount()

        deleter.onResultShown()

        assertEquals(AccountDeletionState.Idle, deleter.state.value)
    }

    /**
     * As a process that stopped after sending the deletion leaves it: prepared, sent, and committed
     * or not. Returns the request's secret.
     */
    private suspend fun deletionLeftBy(previousProcess: UUID, committed: Boolean): String {
        val secret = DeviceProofs.newSecret()
        marker.set(previousProcess, secret)
        remote.prepare(previousProcess, DeviceProofs.hashOf(secret))
        marker.markSent()
        if (committed) remote.delete(previousProcess, secret)
        remote.calls.clear()
        return secret
    }

    // Room runs the purge on its own thread, so finishing on start is awaited in real time.
    private suspend fun AccountDeleter.awaitState(expected: AccountDeletionState) =
        withContext(Dispatchers.Default) { withTimeout(5_000) { state.first { it == expected } } }

    // The session follows the signed-out state in its own collector. The purge sets that state on a
    // database thread, which runs the collector only after the deletion has finished there, so the
    // session can still be settling when the deletion is already Deleted.
    private suspend fun OwnerSession.awaitState(expected: OwnerSessionState) =
        withContext(Dispatchers.Default) { withTimeout(5_000) { state.first { it == expected } } }

    private fun activeDigests() = context.getSystemService(NotificationManager::class.java).activeNotifications
        .filter { it.notification.channelId == ReminderNotifier.CHANNEL_ID }

    private fun digestEntry() = UpcomingOccasion(
        occasion(null, OccasionDetails(OccasionType.CHRISTMAS, null, 24, 12, null, true)),
        null,
        LocalDate.of(2026, 12, 24),
        0,
        null,
    )
}
