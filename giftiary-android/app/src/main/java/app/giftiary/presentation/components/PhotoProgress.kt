package app.giftiary.presentation.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.giftiary.R
import app.giftiary.presentation.theme.GiftiaryTheme

/** Shown while a chosen photo is read, scaled or removed, so the wait has a spoken name. */
@Composable
fun PhotoProgress() {
    val label = stringResource(R.string.progress_photo)
    CircularProgressIndicator(
        modifier = Modifier.size(20.dp).semantics { contentDescription = label },
        color = GiftiaryTheme.colors.primaryAction,
        strokeWidth = 2.dp,
    )
}
