package app.giftiary.presentation.components

import androidx.activity.ComponentActivity
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.giftiary.presentation.theme.GiftiaryTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** When leaving an editor asks first, and what each answer does. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UnsavedChangesGuardTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val question = "Discard changes?"
    private var unsaved by mutableStateOf(false)
    private val gate = UnsavedChangesGate()
    private val events = mutableListOf<String>()

    private fun showEditor(restoration: StateRestorationTester? = null) {
        val content: @Composable () -> Unit = {
            GiftiaryTheme {
                CompositionLocalProvider(LocalUnsavedChangesGate provides gate) {
                    val back = rememberUnsavedChangesGuard(unsaved) { events += "left" }
                    Button(onClick = back) { Text("Close") }
                }
            }
        }
        if (restoration != null) restoration.setContent(content) else compose.setContent(content)
    }

    private val backIsIntercepted: Boolean
        get() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.hasEnabledCallbacks() }

    private fun systemBack() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

    private fun leaveBySection() = compose.runOnIdle { gate.leave { events += "section" } }

    @Test
    fun `a form as it opened is left at once, by any way out`() {
        showEditor()

        assertFalse("system Back is not held", backIsIntercepted)
        compose.onNodeWithText("Close").performClick()
        leaveBySection()

        compose.onNodeWithText(question).assertDoesNotExist()
        assertEquals(listOf("left", "section"), events)
    }

    @Test
    fun `with changes, the editor's Back and system Back ask, and Keep editing stays`() {
        unsaved = true
        showEditor()

        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText(question).assertExists()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithText(question).assertDoesNotExist()

        assertTrue(backIsIntercepted)
        systemBack()
        compose.onNodeWithText(question).assertExists()
        compose.onNodeWithText("Keep editing").performClick()

        assertTrue("nothing left", events.isEmpty())
    }

    @Test
    fun `Discard leaves without asking again`() {
        unsaved = true
        showEditor()

        systemBack()
        compose.onNodeWithText("Discard").performClick()

        compose.onNodeWithText(question).assertDoesNotExist()
        assertEquals(listOf("left"), events)
    }

    @Test
    fun `a section asks too, and goes on only after the editor has closed`() {
        unsaved = true
        showEditor()

        leaveBySection()
        compose.onNodeWithText("Keep editing").performClick()
        assertTrue("kept: the section is not opened", events.isEmpty())

        leaveBySection()
        compose.onNodeWithText("Discard").performClick()
        assertEquals(listOf("left", "section"), events)

        // The editor's own Back afterwards does not go on to the section once more.
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Discard").performClick()
        assertEquals(listOf("left", "section", "left"), events)
    }

    @Test
    fun `a save while the question is open settles it`() {
        unsaved = true
        showEditor()
        systemBack()

        unsaved = false

        compose.onNodeWithText(question).assertDoesNotExist()
        assertFalse(backIsIntercepted)
        leaveBySection()
        assertEquals(listOf("section"), events)
    }

    @Test
    fun `the question stays open across a configuration change`() {
        unsaved = true
        val restoration = StateRestorationTester(compose)
        showEditor(restoration)
        compose.onNodeWithText("Close").performClick()

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText(question).assertExists()
        compose.onNodeWithText("Discard").performClick()
        assertEquals(listOf("left"), events)
    }

    @Test
    fun `an editor not resumed, entering, leaving or held beneath, lets a section go by`() {
        unsaved = true
        val entry = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.STARTED }
            override val lifecycle: Lifecycle get() = registry
        }
        compose.setContent {
            GiftiaryTheme {
                CompositionLocalProvider(LocalUnsavedChangesGate provides gate, LocalLifecycleOwner provides entry) {
                    rememberUnsavedChangesGuard(unsaved) { events += "left" }
                }
            }
        }

        leaveBySection()
        compose.onNodeWithText(question).assertDoesNotExist()
        assertEquals(listOf("section"), events)

        compose.runOnIdle { entry.registry.currentState = Lifecycle.State.RESUMED }
        leaveBySection()
        compose.onNodeWithText(question).assertExists()
    }
}
