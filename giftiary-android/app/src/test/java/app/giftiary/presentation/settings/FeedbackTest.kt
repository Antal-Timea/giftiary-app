package app.giftiary.presentation.settings

import android.content.ClipboardManager
import android.content.Intent
import android.net.MailTo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import app.giftiary.presentation.home.ReminderCardActions
import app.giftiary.presentation.home.ReminderCardState
import app.giftiary.presentation.theme.GiftiaryTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** Settings → About → Send feedback: a new email to the published support address, nothing else. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h2000dp")
class FeedbackTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val events = mutableListOf<String>()

    private fun showSettings() = compose.setContent {
        GiftiaryTheme {
            SettingsContent(
                state = SettingsUiState(),
                email = "anna@example.com",
                reminderState = ReminderCardState.On,
                reminderActions = ReminderCardActions({}, {}, {}, {}),
                actions = SettingsActions(
                    onBack = { events += "back" },
                    onSignOut = { events += "sign out" },
                    onDeleteAccount = { events += "delete" },
                    onDeleteAccountDismiss = {},
                    onDeleteAccountConfirm = {},
                ),
            )
        }
    }

    private fun startedEmail(): Intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity) { "nothing was started" }

    private fun clipboard() = compose.activity.getSystemService(ClipboardManager::class.java)

    @Test
    fun `Settings offers feedback under About, with the address readable, as a full touch target`() {
        showSettings()

        compose.onNodeWithText("Send feedback").performScrollTo().assertHasClickAction()
        compose.onNode(hasClickAction() and hasText("Send feedback")).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Write to us at support@giftiary.app").assertExists()
        compose.onNodeWithText("Copy address").assertDoesNotExist()
    }

    @Test
    fun `feedback opens a new email to the support address, with only a subject and a prompt`() {
        showSettings()

        compose.onNodeWithText("Send feedback").performScrollTo().performClick()

        val email = startedEmail()
        // SENDTO with a mailto address: only mail apps handle it, and nothing is sent from here.
        assertEquals(Intent.ACTION_SENDTO, email.action)
        assertEquals("mailto", email.data?.scheme)
        assertNull(email.`package`)
        assertNull(email.component)
        assertNull(email.type)
        assertNull("no extras: no attachments, account or device details", email.extras)
        assertNull(email.clipData)
        val mail = MailTo.parse(email.dataString!!)
        assertEquals("support@giftiary.app", mail.to)
        assertEquals("Giftiary feedback", mail.subject)
        assertEquals("What would you like to tell us?\n\n", mail.body)
        assertEquals(setOf("to", "subject", "body"), mail.headers.keys)
        assertFalse("the signed-in email", email.dataString!!.contains("anna"))
        assertEquals("nothing else happened", emptyList<String>(), events)
    }

    @Test
    @Config(qualifiers = "hu-w390dp-h2000dp")
    fun `in Hungarian the subject and prompt are Hungarian, accents intact`() {
        showSettings()

        compose.onNodeWithText("Visszajelzés küldése").performScrollTo().performClick()

        val email = startedEmail()
        val mail = MailTo.parse(email.dataString!!)
        assertEquals("support@giftiary.app", mail.to)
        assertEquals("Visszajelzés a Giftiaryről", mail.subject)
        assertEquals("Mit szeretnél elmondani nekünk?\n\n", mail.body)
        // Encoded on the wire, so no client has to guess the character set.
        assertTrue(email.dataString!!.all { it.code < 128 })
    }

    @Test
    fun `without a mail app it says so, and the address can be copied only when asked`() {
        shadowOf(compose.activity.application).checkActivities(true)
        showSettings()

        compose.onNodeWithText("Send feedback").performScrollTo().performClick()

        assertEquals("No email app on this device. You can copy the address instead.", ShadowToast.getTextOfLatestToast())
        assertFalse("nothing copied before the user asks", clipboard().hasPrimaryClip())
        compose.onNodeWithText("Copy address").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals("support@giftiary.app", clipboard().primaryClip!!.getItemAt(0).text.toString())
    }

    @Test
    @Config(sdk = [32], qualifiers = "w390dp-h2000dp")
    fun `before Android 13, which confirms copies itself, the copy is confirmed in a message`() {
        shadowOf(compose.activity.application).checkActivities(true)
        showSettings()

        compose.onNodeWithText("Send feedback").performScrollTo().performClick()
        compose.onNodeWithText("Copy address").performScrollTo().performClick()

        assertEquals("Address copied", ShadowToast.getTextOfLatestToast())
    }

    @Test
    @Config(qualifiers = "w390dp-h2000dp", fontScale = 2f)
    fun `with large text the row is still a full touch target with its address`() {
        showSettings()

        compose.onNodeWithText("Send feedback").performScrollTo()
        compose.onNode(hasClickAction() and hasText("Send feedback")).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Write to us at support@giftiary.app").assertExists()
    }
}
