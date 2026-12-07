package app.giftiary.presentation.navigation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.giftiary.presentation.components.ProvideWidthClass
import app.giftiary.presentation.gifts.ShownPhotos
import app.giftiary.presentation.home.ComingUpContent
import app.giftiary.presentation.people.PeopleContent
import app.giftiary.presentation.people.PeopleScreen
import app.giftiary.presentation.people.PeopleUiState
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.assertNear
import app.giftiary.testing.person
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The floating add rises over the screen above the bar rather than taking a band of its own; the
 * screen stays usable beside it, and its scrolling content still ends clear of it.
 */
@RunWith(RobolectricTestRunner::class)
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@Config(sdk = [34], qualifiers = "w1280dp-h900dp")
class NavigationBarOverhangTest {

    @get:Rule
    val compose = createComposeRule()

    private val add = "Add a gift, idea, wishlist item or person"
    private var width by mutableStateOf(411.dp)
    private var showBar by mutableStateOf(true)
    private var overhang: Dp? = null
    private var added = 0
    private val selections = mutableListOf<AppSection>()

    private fun showFrame(content: @Composable () -> Unit) {
        compose.setContent {
            GiftiaryTheme {
                Box(Modifier.width(width).fillMaxHeight()) {
                    ProvideWidthClass {
                        AdaptiveNavigationFrame(
                            selected = AppSection.HOME,
                            onSelect = { selections += it },
                            showBar = showBar,
                            onAdd = { added++ },
                        ) {
                            overhang = LocalNavigationBarOverhang.current
                            content()
                        }
                    }
                }
            }
        }
    }

    private fun bottomOf(tag: String) = compose.onNodeWithTag(tag).getBoundsInRoot().bottom

    @Test
    fun `the screen runs on up to the bar's sheet, and the add rises over it instead of above it`() {
        showFrame { Box(Modifier.fillMaxSize().testTag("screen")) }

        val screenBottom = bottomOf("screen")
        val addTop = compose.onNodeWithContentDescription(add).getBoundsInRoot().top
        val homeTop = compose.onNodeWithText("Home").getBoundsInRoot().top

        assertNear(screenBottom - AddOverhang, addTop, "the add's top, over the screen")
        assertTrue("the bar's items stay below the screen ($homeTop vs $screenBottom)", homeTop >= screenBottom)
        assertTrue("the screen ends above the window's bottom", screenBottom < compose.onRoot().getBoundsInRoot().bottom)
    }

    @Test
    fun `the add answers a tap where it rises over the screen, and the sections stay selectable`() {
        showFrame { Box(Modifier.fillMaxSize().testTag("screen")) }
        val screenBottom = bottomOf("screen")
        val addBounds = compose.onNodeWithContentDescription(add).getBoundsInRoot()
        assertTrue("part of the add is over the screen", addBounds.top < screenBottom)

        // Just inside the add's top, well above where the bar itself begins.
        compose.onNodeWithContentDescription(add).performTouchInput { click(Offset(centerX, 4f)) }
        listOf("Home", "People", "Gifts", "Lists").forEach { compose.onNodeWithText(it).performClick() }

        assertEquals(1, added)
        assertEquals(listOf(AppSection.HOME, AppSection.PEOPLE, AppSection.GIFTS, AppSection.WISHLISTS), selections)
    }

    @Test
    fun `beside the add a tap reaches the screen behind it, and on the add only the add`() {
        var screenTaps = 0
        showFrame { Box(Modifier.fillMaxSize().testTag("screen").clickable { screenTaps++ }) }
        val screenBottom = bottomOf("screen")
        val addBounds = compose.onNodeWithContentDescription(add).getBoundsInRoot()

        // Where the add rises over the screen, but well to its side: nothing of the bar is there.
        compose.onNodeWithTag("screen").performTouchInput { click(Offset(40.dp.toPx(), (screenBottom - 10.dp).toPx())) }
        assertEquals(1, screenTaps)
        assertEquals(0, added)

        compose.onRoot().performTouchInput { click(Offset(((addBounds.left + addBounds.right) / 2).toPx(), (addBounds.top + 10.dp).toPx())) }
        assertEquals(1, screenTaps)
        assertEquals(1, added)
    }

    @Test
    fun `screens are told of the overhang only while the bar is shown`() {
        showFrame {}
        assertEquals(AddOverhang, overhang)

        showBar = false
        compose.waitForIdle()
        assertEquals(0.dp, overhang)

        showBar = true
        width = 900.dp
        compose.waitForIdle()
        compose.onNodeWithTag(NAVIGATION_RAIL_TAG).assertExists()
        assertEquals(0.dp, overhang)
    }

    @Test
    fun `a long list scrolled to its end brings its last row clear of the add`() {
        val people = (1..30).map { person("Person %02d".format(it)) }
        showFrame {
            PeopleScreen(
                state = PeopleUiState(content = PeopleContent.Loaded(people)),
                photos = ShownPhotos.of(emptyMap()),
                comingUp = ComingUpContent.Loaded(emptyList()),
                onQueryChange = {},
                onAddPerson = {},
                onOpenPerson = {},
                modifier = Modifier.testTag("screen"),
            )
        }
        val addTop = bottomOf("screen") - AddOverhang

        val list = compose.onNode(hasScrollAction())
        list.performScrollToNode(hasText("Person 30"))
        // Past merely showing the last row, on to the very end of the list.
        repeat(3) { list.performTouchInput { swipeUp() } }
        compose.waitForIdle()

        val lastBottom = compose.onNodeWithText("Person 30").getBoundsInRoot().bottom
        assertTrue("the last row ends at $lastBottom, the add starts at $addTop", lastBottom <= addTop)
    }
}
