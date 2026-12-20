package app.giftiary.presentation.settings

import android.content.Intent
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** Settings → About → Share Giftiary: Android's share sheet with the website, and nothing else. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h2000dp")
class ShareAppTest {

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

    private fun startedChooser(): Intent = checkNotNull(shadowOf(compose.activity).nextStartedActivity) { "nothing was started" }

    @Test
    fun `Settings offers sharing the app under About, as a full touch target`() {
        showSettings()

        compose.onNodeWithText("Share Giftiary")
            .performScrollTo()
            .assertHasClickAction()
        compose.onNode(hasClickAction() and hasText("Share Giftiary")).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Tell a friend about the app").assertExists()
    }

    @Test
    fun `sharing opens Android's share sheet with the invitation and the website`() {
        showSettings()

        compose.onNodeWithText("Share Giftiary").performScrollTo().performClick()

        val chooser = startedChooser()
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertEquals("Share Giftiary", chooser.getCharSequenceExtra(Intent.EXTRA_TITLE))
        // No app chosen in advance: the user picks one.
        assertNull(chooser.`package`)
        assertNull(chooser.component)
        val send = checkNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("text/plain", send.type)
        assertNull(send.`package`)
        assertNull(send.component)
        assertEquals(
            "I use Giftiary to remember, plan and share gifts. Have a look: https://giftiary.app/",
            send.getStringExtra(Intent.EXTRA_TEXT),
        )
    }

    @Test
    fun `only the invitation goes with it, nothing about the user`() {
        showSettings()

        compose.onNodeWithText("Share Giftiary").performScrollTo().performClick()

        val send = checkNotNull(startedChooser().getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(setOf(Intent.EXTRA_TEXT), send.extras?.keySet())
        assertFalse("the signed-in email", send.getStringExtra(Intent.EXTRA_TEXT)!!.contains("anna@example.com"))
        assertNull(send.data)
        // Android copies the text into the clip data when the share sheet starts: only that text.
        send.clipData?.let { clip ->
            assertEquals(1, clip.itemCount)
            assertEquals(send.getStringExtra(Intent.EXTRA_TEXT), clip.getItemAt(0).text.toString())
        }
        assertEquals("nothing else happened", emptyList<String>(), events)
    }

    @Test
    @Config(qualifiers = "hu-w390dp-h2000dp")
    fun `in Hungarian the invitation is Hungarian, with the same website`() {
        showSettings()

        compose.onNodeWithText("Giftiary megosztása").performScrollTo().performClick()

        val chooser = startedChooser()
        assertEquals("Giftiary megosztása", chooser.getCharSequenceExtra(Intent.EXTRA_TITLE))
        assertEquals(
            "A Giftiaryben jegyzem fel, tervezem és osztom meg az ajándékokat. Nézd meg: https://giftiary.app/",
            chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!.getStringExtra(Intent.EXTRA_TEXT),
        )
    }

    @Test
    fun `a device where nothing can share says so instead of crashing`() {
        // Starting an activity nothing resolves then fails, as on such a device.
        shadowOf(compose.activity.application).checkActivities(true)
        showSettings()

        compose.onNodeWithText("Share Giftiary").performScrollTo().performClick()

        assertEquals("No app on this device can share this.", ShadowToast.getTextOfLatestToast())
    }

    @Test
    @Config(qualifiers = "w390dp-h2000dp", fontScale = 2f)
    fun `with large text the row is still whole and a full touch target`() {
        showSettings()

        compose.onNodeWithText("Share Giftiary").performScrollTo()
        compose.onNode(hasClickAction() and hasText("Share Giftiary")).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Tell a friend about the app").assertExists()
    }
}
