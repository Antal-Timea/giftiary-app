package app.giftiary.presentation.auth

import android.view.WindowManager
import androidx.activity.ComponentActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecureWindowTest {

    private val window = Robolectric.buildActivity(ComponentActivity::class.java).setup().get().window
    private val secure get() = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Test
    fun `overlapping forms keep the block until the last one hides its password`() {
        SecureWindow.acquire(window)
        SecureWindow.acquire(window)
        SecureWindow.release(window)
        assertTrue("the other form still shows a password", secure)

        SecureWindow.release(window)
        assertFalse(secure)
    }

    @Test
    fun `a block the window already had is kept`() {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        SecureWindow.acquire(window)
        SecureWindow.release(window)
        assertTrue(secure)
    }

    @Test
    fun `an extra release changes nothing`() {
        SecureWindow.release(window)
        assertFalse(secure)
        SecureWindow.acquire(window)
        SecureWindow.release(window)
        SecureWindow.release(window)
        assertFalse(secure)
    }
}
