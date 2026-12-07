package app.giftiary.presentation.components

import android.content.ActivityNotFoundException
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.giftiary.domain.model.Money
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.presentation.wishlists.WishRowContent
import app.giftiary.testing.RecordingUriHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** View link on a wish row, as the owner and guests see it. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebLinkTest {

    @get:Rule
    val compose = createComposeRule()

    private val opened = mutableListOf<String>()

    private fun row(productUrl: String?, handler: UriHandler = RecordingUriHandler(opened)) {
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                GiftiaryTheme { WishRowContent(name = "Lamp", note = null, price = Money(12990, "HUF"), productUrl = productUrl) }
            }
        }
    }

    @Test
    fun `View link opens the address as stored`() {
        val link = "https://bücher.de/lampe?farbe=messing#bewertungen"
        row(link)

        compose.onNodeWithText("View link").performClick()

        assertEquals(listOf(link), opened)
        assertNull("nothing to say when it opened", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `with no app to open it, the tap says so instead of doing nothing`() {
        row("https://example.com/lamp", RecordingUriHandler(opened) { ActivityNotFoundException() })

        compose.onNodeWithText("View link").performClick()

        assertEquals("No app on this device can open this link.", ShadowToast.getTextOfLatestToast())
    }

    @Test
    @Config(qualifiers = "hu")
    fun `the message is said in Hungarian`() {
        row("https://example.com/lamp", RecordingUriHandler(opened) { ActivityNotFoundException() })

        compose.onNodeWithText("Link megnyitása").performClick()

        assertEquals("A link nem nyitható meg ezen az eszközön.", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `the platform's own refusal is handled the same way`() {
        // AndroidUriHandler reports a missing browser as IllegalArgumentException.
        row("https://example.com/lamp", RecordingUriHandler(opened) { IllegalArgumentException("Can't open") })

        compose.onNodeWithText("View link").performClick()

        assertEquals("No app on this device can open this link.", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a stored link that is not a web address is not offered`() {
        compose.setContent {
            GiftiaryTheme {
                Column {
                    listOf("example.com/lamp", "javascript:alert(1)", "https://exa mple.com").forEach {
                        WishRowContent(name = it, note = null, price = Money(12990, "HUF"), productUrl = it)
                    }
                }
            }
        }

        compose.onNodeWithText("javascript:alert(1)").assertExists()
        compose.onNodeWithText("View link").assertDoesNotExist()
    }
}
