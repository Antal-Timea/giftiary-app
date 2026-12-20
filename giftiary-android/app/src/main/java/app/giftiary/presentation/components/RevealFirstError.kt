package app.giftiary.presentation.components

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester

/** A form control that a failed save can send focus to, and scroll into view. */
@Stable
class ErrorFocus {
    internal val focus = FocusRequester()
    internal val view = BringIntoViewRequester()
}

@Composable
fun rememberErrorFocus(): ErrorFocus = remember { ErrorFocus() }

fun Modifier.errorFocus(target: ErrorFocus): Modifier = bringIntoViewRequester(target.view).focusRequester(target.focus)

/**
 * After a save or submit that failed validation, moves input focus to the first field of the form
 * that shows an error, in reading order, and scrolls it into view. The field carries its error in
 * semantics; whether a screen reader follows input focus there is device behaviour.
 *
 * [reveal] is the screen state's one-time request, set only by an explicit failed save. Calling
 * [onRevealed] consumes it, so recomposition, typing or returning to the screen never moves focus
 * again, while every new failed save, even with the same error, does. Saves made before the
 * request is handled (within a frame) are one request. [fields] pairs each field's "shows an
 * error" with its [ErrorFocus], in the order the form reads.
 */
@Composable
fun RevealFirstError(reveal: Boolean, onRevealed: () -> Unit, vararg fields: Pair<Boolean, ErrorFocus>) {
    val current by rememberUpdatedState(fields.toList())
    val consume by rememberUpdatedState(onRevealed)
    // Runs after the composition that shows the errors, so the field to focus is in place.
    LaunchedEffect(reveal) {
        if (!reveal) return@LaunchedEffect
        val target = current.firstOrNull { (invalid, _) -> invalid }?.second
        // A field that is not there or cannot take focus is skipped; the request still ends here.
        if (target != null && target.focus.requestFocus()) {
            // A field that already had focus is not scrolled to again by focusing it, so the
            // request scrolls it; it is consumed only after, as consuming ends this effect.
            target.view.bringIntoView()
        }
        consume()
    }
}
