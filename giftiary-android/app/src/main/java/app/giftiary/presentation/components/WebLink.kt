package app.giftiary.presentation.components

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import app.giftiary.R

/**
 * Opens a stored link in the browser. A device with nothing that opens web links is not an app
 * error, but the tap must not look broken either, so it is said in a short message.
 */
@Composable
fun rememberWebLinkOpener(): (String) -> Unit {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val noApp = stringResource(R.string.link_no_app)
    return remember(uriHandler, context, noApp) {
        { url ->
            try {
                uriHandler.openUri(url)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, noApp, Toast.LENGTH_SHORT).show()
            } catch (_: IllegalArgumentException) {
                // How AndroidUriHandler reports that no activity could be started.
                Toast.makeText(context, noApp, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
