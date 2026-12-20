package app.giftiary

import android.content.Intent
import android.net.Uri
import app.giftiary.data.remote.RemoteAccounts
import app.giftiary.data.sync.ForegroundSyncCoordinator
import app.giftiary.data.sync.FullSyncRequester
import app.giftiary.data.sync.SyncPuller
import app.giftiary.data.sync.SyncRunner
import app.giftiary.data.user.DeletedAccountCheckRequester
import app.giftiary.domain.model.InviteToken
import app.giftiary.presentation.sharing.PendingJoin
import app.giftiary.testing.FakeAccountDeletion
import app.giftiary.presentation.sharing.PendingWishlistJoin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MainActivityTest {

    @Test
    fun `every start of the activity asks once for a full sync, the deleted-account check and an unsettled deletion`() {
        var requests = 0
        var checks = 0
        // Never created: Hilt injects on create, and the only dependencies onStart uses are set here.
        val activity = Robolectric.buildActivity(MainActivity::class.java)
        activity.get().fullSyncRequester = FullSyncRequester { requests++ }
        activity.get().deletedAccountCheck = DeletedAccountCheckRequester { checks++ }
        val deletion = FakeAccountDeletion()
        activity.get().accountDeletion = deletion

        activity.start()
        assertEquals(1, requests)
        assertEquals(1, checks)
        assertEquals(1, deletion.retryCalls)

        activity.stop().start()
        assertEquals(2, requests)
        assertEquals(2, checks)
        assertEquals(2, deletion.retryCalls)
    }

    @Test
    fun `an invite opened while the app runs is held in memory and leaves the intent without its token`() {
        val pending = PendingWishlistJoin()
        val activity = Robolectric.buildActivity(MainActivity::class.java)
        activity.get().pendingWishlistJoin = pending
        val token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_AbCdE"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://giftiary.app/join/#$token"))

        activity.newIntent(intent)

        assertEquals(PendingJoin.Invite(InviteToken.of(token)!!), pending.take())
        assertNull(intent.data)
        assertNull(activity.get().intent.data)
    }

    @Test
    fun `the activity can only ask for sync, never sync itself`() {
        val syncTypes = setOf(ForegroundSyncCoordinator::class.java, SyncRunner::class.java, SyncPuller::class.java, RemoteAccounts::class.java)

        assertTrue(MainActivity::class.java.declaredFields.none { it.type in syncTypes })
    }
}
