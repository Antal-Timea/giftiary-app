package app.giftiary.presentation.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LeaveWhenGoneTest {

    @get:Rule
    val compose = createComposeRule()

    private val page = object : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private var gone by mutableStateOf(false)
    private var leaves = 0

    private fun showPage(state: Lifecycle.State) {
        page.registry.currentState = state
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides page) {
                LeaveWhenGone(gone = gone, leave = { leaves++ })
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `a page in front leaves once what it shows is gone`() {
        showPage(Lifecycle.State.RESUMED)
        assertEquals(0, leaves)

        gone = true
        compose.waitForIdle()

        assertEquals(1, leaves)
    }

    @Test
    fun `a page still entering leaves only once it is in front`() {
        gone = true
        showPage(Lifecycle.State.STARTED)
        assertEquals(0, leaves)

        compose.runOnIdle { page.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()

        assertEquals(1, leaves)
    }
}
