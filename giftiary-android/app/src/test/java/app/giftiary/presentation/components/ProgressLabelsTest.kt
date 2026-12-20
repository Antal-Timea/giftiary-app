package app.giftiary.presentation.components

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import app.giftiary.presentation.theme.GiftiaryTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Waiting indicators say what is being waited for and stay indeterminate progress bars. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProgressLabelsTest {

    @get:Rule
    val compose = createComposeRule()

    private val indeterminate = SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate)

    @Test
    fun `the full-screen loading indicator is named once`() {
        compose.setContent { GiftiaryTheme { LoadingContent() } }
        compose.onNodeWithContentDescription("Loading").assert(indeterminate)
        compose.onAllNodesWithContentDescription("Loading").assertCountEquals(1)
    }

    @Test
    fun `a photo being worked on is named`() {
        compose.setContent { GiftiaryTheme { PhotoProgress() } }
        compose.onNodeWithContentDescription("Working on the photo").assert(indeterminate)
    }

    @Test
    @Config(qualifiers = "hu")
    fun `the names are in Hungarian`() {
        compose.setContent { GiftiaryTheme { LoadingContent() } }
        compose.onNodeWithContentDescription("Betöltés").assert(indeterminate)
    }

    @Test
    @Config(qualifiers = "hu")
    fun `the photo name is in Hungarian`() {
        compose.setContent { GiftiaryTheme { PhotoProgress() } }
        compose.onNodeWithContentDescription("A fotó feldolgozása").assert(indeterminate)
    }
}
