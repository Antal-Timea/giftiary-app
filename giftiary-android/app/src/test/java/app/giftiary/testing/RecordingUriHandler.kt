package app.giftiary.testing

import androidx.compose.ui.platform.UriHandler

/** Records what would have been opened; [failure] stands in for a device on which nothing can open it. */
class RecordingUriHandler(
    private val opened: MutableList<String>,
    private val failure: (() -> Exception)? = null,
) : UriHandler {
    override fun openUri(uri: String) {
        failure?.let { throw it() }
        opened += uri
    }
}
