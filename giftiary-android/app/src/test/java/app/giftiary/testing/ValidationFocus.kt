package app.giftiary.testing

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.annotation.StringRes
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows.shadowOf

/** The control that carries [message] as its error, which is what a screen reader announces with it. */
fun hasError(message: String) = SemanticsMatcher.expectValue(SemanticsProperties.Error, message)

/** The control that carries the string [res] as its error, in the test's locale. */
fun hasError(@StringRes res: Int, vararg args: Any) =
    hasError(ApplicationProvider.getApplicationContext<Context>().getString(res, *args))

/** Whether the soft keyboard was asked to show. */
fun keyboardShown(): Boolean {
    val imm = ApplicationProvider.getApplicationContext<Context>().getSystemService(InputMethodManager::class.java)
    return shadowOf(imm).isSoftInputVisible
}
