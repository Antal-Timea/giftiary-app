package app.giftiary.presentation.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.giftiary.R
import app.giftiary.presentation.theme.GiftiarySpacing
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.presentation.theme.GiftiaryType
import kotlinx.coroutines.flow.first

@Composable
fun LoadingContent(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val label = stringResource(R.string.progress_loading)
        CircularProgressIndicator(
            modifier = Modifier.semantics { contentDescription = label },
            color = GiftiaryTheme.colors.primaryAction,
        )
    }
}

/**
 * Centered full-screen message for empty and error states. The optional [title] carries the
 * editorial voice; the [message] explains what to do next.
 */
@Composable
fun MessageContent(
    message: String,
    modifier: Modifier = Modifier,
    title: String? = null,
) {
    val colors = GiftiaryTheme.colors
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = GiftiarySpacing.xxl, vertical = GiftiarySpacing.xl),
        verticalArrangement = Arrangement.spacedBy(GiftiarySpacing.m, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (title != null) {
            Text(
                text = title,
                modifier = Modifier.semantics { heading() },
                style = GiftiaryType.sheetTitle,
                color = colors.textPrimary,
                textAlign = TextAlign.Center,
            )
        }
        Text(
            text = message,
            style = GiftiaryType.body,
            color = colors.textSecondary,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Leaves a page once what it shows is [gone]: deleted on the page, or elsewhere, in another
 * section's stack or on another device. Such a page can come back with its section, so without
 * this it would only say that its entry no longer exists. It waits until the page is in front: one
 * restored by a section tap is still entering, and a close dropped then would leave it showing.
 */
@Composable
fun LeaveWhenGone(gone: Boolean, leave: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentLeave by rememberUpdatedState(leave)
    LaunchedEffect(gone, lifecycle) {
        if (gone) {
            lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
            currentLeave()
        }
    }
}
