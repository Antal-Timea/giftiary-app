package app.giftiary.presentation.auth

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import app.giftiary.R
import app.giftiary.presentation.components.GiftiaryPrimaryButton
import app.giftiary.presentation.components.GiftiarySecondaryButton
import app.giftiary.presentation.components.GiftiaryTaskHeader
import app.giftiary.presentation.components.GiftiaryTextAction
import app.giftiary.presentation.settings.SettingsScreen
import app.giftiary.presentation.theme.GiftiarySpacing
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.presentation.theme.GiftiaryType

/**
 * Stands between a signed-in account and the app until the current Terms are accepted. Signing out
 * and deleting the account stay reachable without accepting: settings open from here.
 */
@Composable
fun TermsGate(onAccept: () -> Unit, onSignOut: () -> Unit, modifier: Modifier = Modifier) {
    var settings by rememberSaveable { mutableStateOf(false) }
    if (settings) {
        BackHandler { settings = false }
        SettingsScreen(
            viewModel = hiltViewModel(),
            reminders = hiltViewModel(),
            onBack = { settings = false },
            onSignOut = onSignOut,
        )
    } else {
        TermsScreen(onAccept = onAccept, onOpenSettings = { settings = true }, onSignOut = onSignOut, modifier = modifier)
    }
}

@Composable
fun TermsScreen(onAccept: () -> Unit, onOpenSettings: () -> Unit, onSignOut: () -> Unit, modifier: Modifier = Modifier) {
    val uriHandler = LocalUriHandler.current
    val url = stringResource(R.string.settings_terms_url)
    AuthPage(modifier) {
        GiftiaryTaskHeader(
            title = stringResource(R.string.terms_accept_title),
            subtitle = stringResource(R.string.terms_accept_message),
            onBack = null,
        )
        GiftiaryTextAction(
            text = stringResource(R.string.terms_read),
            // Without a browser there is nothing to open it in; that is not an app error.
            onClick = { runCatching { uriHandler.openUri(url) } },
            underline = true,
        )
        Text(
            text = stringResource(R.string.terms_accept_note),
            style = GiftiaryType.bodySmall,
            color = GiftiaryTheme.colors.textSecondary,
            modifier = Modifier.padding(top = GiftiarySpacing.m),
        )
        GiftiaryPrimaryButton(
            text = stringResource(R.string.terms_accept),
            onClick = onAccept,
            modifier = Modifier.fillMaxWidth().padding(top = GiftiarySpacing.l),
        )
        GiftiarySecondaryButton(
            text = stringResource(R.string.terms_account_settings),
            onClick = onOpenSettings,
            modifier = Modifier.fillMaxWidth().padding(top = GiftiarySpacing.m),
        )
        GiftiaryTextAction(
            text = stringResource(R.string.auth_sign_out),
            onClick = onSignOut,
            modifier = Modifier.padding(top = GiftiarySpacing.m),
        )
    }
}

@PreviewLightDark
@Composable
private fun TermsPreview() {
    GiftiaryTheme {
        TermsScreen(onAccept = {}, onOpenSettings = {}, onSignOut = {})
    }
}
