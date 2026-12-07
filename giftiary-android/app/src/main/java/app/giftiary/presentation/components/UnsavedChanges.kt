package app.giftiary.presentation.components

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.giftiary.R

/**
 * Lets navigation that does not go through an editor's own Back, such as a section of the
 * navigation rail, ask the editor in front first: [leave] runs at once while nothing is unsaved,
 * and otherwise once the user has agreed to discard the changes and the editor has closed.
 */
@Stable
class UnsavedChangesGate {
    private var ask: ((proceed: () -> Unit) -> Unit)? = null

    fun leave(proceed: () -> Unit) {
        ask?.invoke(proceed) ?: proceed()
    }

    internal fun hold(ask: (proceed: () -> Unit) -> Unit): () -> Unit {
        this.ask = ask
        return { if (this.ask === ask) this.ask = null }
    }
}

val LocalUnsavedChangesGate = staticCompositionLocalOf<UnsavedChangesGate?> { null }

/**
 * Keeps an editor with [hasUnsavedChanges] from being left by accident. System and predictive Back,
 * the returned action (for the editor's own Back) and [LocalUnsavedChangesGate] ask first; a form
 * left as it opened goes straight to [onLeave]. Keep editing, or dismissing the question, stays on
 * the editor with everything entered.
 */
@Composable
fun rememberUnsavedChangesGuard(hasUnsavedChanges: Boolean, onLeave: () -> Unit): () -> Unit {
    val unsaved by rememberUpdatedState(hasUnsavedChanges)
    val leave by rememberUpdatedState(onLeave)
    var asking by rememberSaveable { mutableStateOf(false) }
    // Where the gate was going once the editor is left; null for the editor's own way out. Not
    // kept across a configuration change, after which Discard only leaves the editor.
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }

    BackHandler(enabled = hasUnsavedChanges) { asking = true }

    // A save, or the entry going away, can settle the editor while the question is open.
    LaunchedEffect(hasUnsavedChanges) {
        if (!hasUnsavedChanges) {
            asking = false
            pending = null
        }
    }

    // Only the destination in front, settled there, answers for the rail: one still entering or
    // leaving, or held under another, is not resumed, and its own way out would not run.
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    val gate = LocalUnsavedChangesGate.current
    if (gate != null && hasUnsavedChanges && resumed) {
        DisposableEffect(gate) {
            onDispose(
                gate.hold { proceed ->
                    pending = proceed
                    asking = true
                },
            )
        }
    }

    if (asking && hasUnsavedChanges) {
        GiftiaryConfirmDialog(
            title = stringResource(R.string.unsaved_changes_title),
            message = stringResource(R.string.unsaved_changes_message),
            confirmLabel = stringResource(R.string.unsaved_changes_discard),
            dismissLabel = stringResource(R.string.unsaved_changes_keep),
            onConfirm = {
                asking = false
                val proceed = pending
                pending = null
                // Closed first: a section keeps its pages for the next visit, and a discarded
                // editor must not be among them.
                leave()
                proceed?.invoke()
            },
            onDismiss = {
                asking = false
                pending = null
            },
        )
    }

    return remember {
        {
            if (unsaved) {
                pending = null
                asking = true
            } else {
                leave()
            }
        }
    }
}
