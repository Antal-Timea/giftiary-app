package app.giftiary.presentation.navigation

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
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
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.giftiary.presentation.components.ProvideWidthClass
import app.giftiary.presentation.gifts.ShownPhotos
import app.giftiary.presentation.home.ComingUpContent
import app.giftiary.presentation.people.EditorStatus
import app.giftiary.presentation.people.PeopleContent
import app.giftiary.presentation.people.PeopleScreen
import app.giftiary.presentation.people.PeopleUiState
import app.giftiary.presentation.people.PersonEditorDeletion
import app.giftiary.presentation.people.PersonEditorScreen
import app.giftiary.presentation.people.PersonEditorUiState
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
 * The window is edge to edge, so the keyboard reaches the app only as an inset. While it is open
 * the browsing screens end at its top and the bar steps aside; each layout makes room for it once.
 */
@RunWith(RobolectricTestRunner::class)
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@Config(sdk = [34], qualifiers = "w1280dp-h900dp")
class KeyboardInsetsTest {

    @get:Rule
    val compose = createComposeRule()

    private val add = "Add a gift, idea, wishlist item or person"
    private val keyboardHeight = 300.dp
    private var width by mutableStateOf(411.dp)
    private var showBar by mutableStateOf(true)
    private var overhang: Dp? = null
    private lateinit var view: View

    private fun showFrame(content: @Composable () -> Unit) {
        compose.setContent {
            view = LocalView.current
            GiftiaryTheme {
                Box(Modifier.width(width).fillMaxHeight()) {
                    ProvideWidthClass {
                        AdaptiveNavigationFrame(selected = AppSection.PEOPLE, onSelect = {}, showBar = showBar) {
                            overhang = LocalNavigationBarOverhang.current
                            content()
                        }
                    }
                }
            }
        }
    }

    /** What the system sends as the keyboard opens ([height]) or closes (null). */
    private fun keyboard(height: Dp?) {
        compose.runOnUiThread {
            val bottom = height?.let { with(compose.density) { it.roundToPx() } } ?: 0
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, bottom))
                .setVisible(WindowInsetsCompat.Type.ime(), height != null)
                .build()
            ViewCompat.dispatchApplyWindowInsets(view, insets)
        }
        compose.waitForIdle()
    }

    private fun bottomOf(tag: String) = compose.onNodeWithTag(tag).getBoundsInRoot().bottom

    private val windowBottom get() = compose.onRoot().getBoundsInRoot().bottom

    private fun people(count: Int, modifier: Modifier = Modifier): @Composable () -> Unit = {
        PeopleScreen(
            state = PeopleUiState(content = PeopleContent.Loaded((1..count).map { person("Person %02d".format(it)) })),
            photos = ShownPhotos.of(emptyMap()),
            comingUp = ComingUpContent.Loaded(emptyList()),
            onQueryChange = {},
            onAddPerson = {},
            onOpenPerson = {},
            modifier = modifier,
        )
    }

    @Test
    fun `while typing the bar steps aside and the screen ends at the keyboard, and closing it restores both`() {
        showFrame { Box(Modifier.fillMaxSize().testTag("screen")) }
        val screenBottom = bottomOf("screen")

        keyboard(keyboardHeight)
        compose.onNodeWithText("Home").assertDoesNotExist()
        compose.onNodeWithContentDescription(add).assertDoesNotExist()
        assertEquals(0.dp, overhang)
        assertNear(windowBottom - keyboardHeight, bottomOf("screen"), "the screen's bottom, at the keyboard's top")

        keyboard(null)
        compose.onNodeWithText("Home").assertExists()
        compose.onNodeWithContentDescription(add).assertExists()
        assertEquals(AddOverhang, overhang)
        assertNear(screenBottom, bottomOf("screen"), "the screen's bottom, back above the bar")
    }

    @Test
    fun `room for the keyboard is made once, so a screen that asks for it again gets nothing more`() {
        showFrame {
            Box(Modifier.fillMaxSize().testTag("screen")) {
                Box(Modifier.fillMaxSize().imePadding().testTag("inner"))
            }
        }

        keyboard(keyboardHeight)

        assertNear(bottomOf("screen"), bottomOf("inner"), "the inner bottom, not lifted a second time")
    }

    @Test
    fun `a task flow without the bar keeps its own keyboard handling`() {
        showBar = false
        showFrame {
            Box(Modifier.fillMaxSize().testTag("screen")) {
                Box(Modifier.fillMaxSize().imePadding().testTag("inner"))
            }
        }

        keyboard(keyboardHeight)

        assertNear(windowBottom, bottomOf("screen"), "the frame leaves the task flow's page whole")
        assertNear(windowBottom - keyboardHeight, bottomOf("inner"), "the task flow's own room for the keyboard")
    }

    @Test
    fun `with the keyboard open a long list still scrolls its last row above it`() {
        showFrame(people(30, Modifier.testTag("screen")))
        keyboard(keyboardHeight)

        val list = compose.onNode(hasScrollAction())
        list.performScrollToNode(hasText("Person 30"))
        repeat(3) { list.performTouchInput { swipeUp() } }
        compose.waitForIdle()

        val lastBottom = compose.onNodeWithText("Person 30").getBoundsInRoot().bottom
        val keyboardTop = windowBottom - keyboardHeight
        assertTrue("the last row ends at $lastBottom, the keyboard starts at $keyboardTop", lastBottom <= keyboardTop)
    }

    @Test
    fun `beside the rail the floating add steps aside while typing too`() {
        width = 900.dp
        showFrame(people(3))
        compose.onNodeWithText("Add person").assertExists()

        keyboard(keyboardHeight)
        compose.onNodeWithText("Add person").assertDoesNotExist()

        keyboard(null)
        compose.onNodeWithText("Add person").assertExists()
    }

    @Test
    fun `an editor scrolls in the space above the keyboard, so the field being typed in comes into view`() {
        showBar = false
        showFrame {
            PersonEditorScreen(
                state = PersonEditorUiState(isNewPerson = true, status = EditorStatus.EDITING),
                onBack = {},
                onNameChange = {},
                onRelationshipChange = {},
                onSave = {},
                onSaveErrorShown = {},
                deletion = PersonEditorDeletion(onRequested = {}, onDismissed = {}, onConfirmed = {}, onErrorShown = {}),
            )
        }
        val tallKeyboard = 560.dp
        val field = compose.onNodeWithText("Relationship (optional)", useUnmergedTree = true)
        assertTrue("the field starts where the keyboard will cover it", field.getBoundsInRoot().bottom > windowBottom - tallKeyboard)

        field.performClick()
        keyboard(tallKeyboard)

        val keyboardTop = windowBottom - tallKeyboard
        assertNear(keyboardTop, compose.onNode(hasScrollAction()).getBoundsInRoot().bottom, "the editor's scrolling ends at the keyboard")
        val fieldBottom = field.getBoundsInRoot().bottom
        assertTrue("the field ends at $fieldBottom, the keyboard starts at $keyboardTop", fieldBottom <= keyboardTop)
    }
}
