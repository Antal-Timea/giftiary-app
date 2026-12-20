package app.giftiary.presentation.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.giftiary.R
import app.giftiary.data.auth.ProviderSignInState
import app.giftiary.domain.repository.AuthProvider
import app.giftiary.presentation.components.GiftiaryAdaptivePreviews
import app.giftiary.presentation.components.GiftiaryPrimaryButton
import app.giftiary.presentation.components.GiftiaryTaskHeader
import app.giftiary.presentation.components.GiftiaryTextAction
import app.giftiary.presentation.theme.GiftiaryShapes
import app.giftiary.presentation.theme.GiftiarySpacing
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.presentation.theme.GiftiaryType

@Composable
fun SignInScreen(
    viewModel: SignInViewModel,
    onCreateAccount: () -> Unit,
    onForgotPassword: (email: String) -> Unit,
    modifier: Modifier = Modifier,
    joinPending: Boolean = false,
    providerViewModel: ProviderSignInViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val providerState by providerViewModel.state.collectAsStateWithLifecycle()
    val providers by providerViewModel.providers.collectAsStateWithLifecycle()
    SignInContent(
        state = state,
        onEmailChange = viewModel::onEmailChange,
        onPasswordChange = viewModel::onPasswordChange,
        onSubmit = viewModel::submit,
        onFirstErrorRevealed = viewModel::onFirstErrorRevealed,
        onCreateAccount = onCreateAccount,
        onForgotPassword = { onForgotPassword(state.email) },
        providers = providers,
        providerState = providerState,
        onProvider = rememberProviderClick(providerViewModel),
        joinPending = joinPending,
        modifier = modifier,
    )
}

/**
 * The approved Sign in board: the welcome, the providers this build offers, then email and
 * password, Forgot password, Sign in, and the way to a new account.
 */
@Composable
internal fun SignInContent(
    state: CredentialsUiState,
    onEmailChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onCreateAccount: () -> Unit,
    onForgotPassword: () -> Unit,
    providers: List<AuthProvider>,
    providerState: ProviderSignInState,
    onProvider: (AuthProvider) -> Unit,
    modifier: Modifier = Modifier,
    joinPending: Boolean = false,
    onFirstErrorRevealed: () -> Unit = {},
) {
    val colors = GiftiaryTheme.colors
    // One sign-in at a time: email and provider buttons wait for each other.
    val providerBusy = providerState.isBusy
    AuthPage(modifier, decorated = true) {
        SignInHeader(title = stringResource(R.string.auth_sign_in_title), subtitle = stringResource(R.string.auth_sign_in_message))
        // An invite opened while signed out waits in memory and opens once signed in.
        if (joinPending) {
            Text(
                text = stringResource(R.string.auth_join_pending),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.infoSurface, GiftiaryShapes.container)
                    .padding(GiftiarySpacing.l),
                style = GiftiaryType.bodySmall,
                color = colors.textPrimary,
            )
        }
        ProviderSignInSection(
            providers = providers,
            state = providerState,
            onProvider = onProvider,
            enabled = !state.isSubmitting,
            modifier = Modifier.fillMaxWidth().padding(top = GiftiarySpacing.s),
        )
        // Forgot password sits right under the password it is about; its touch target is the gap.
        Column(Modifier.fillMaxWidth()) {
            CredentialsFields(
                state = state,
                onEmailChange = onEmailChange,
                onPasswordChange = onPasswordChange,
                onSubmit = onSubmit,
                showPasswordHint = false,
                modifier = Modifier.fillMaxWidth(),
                onFirstErrorRevealed = onFirstErrorRevealed,
            )
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                GiftiaryTextAction(
                    text = stringResource(R.string.auth_forgot_password),
                    onClick = onForgotPassword,
                    enabled = !state.isSubmitting && !providerBusy,
                )
            }
        }
        GiftiaryPrimaryButton(
            text = stringResource(R.string.auth_sign_in),
            onClick = onSubmit,
            modifier = Modifier.fillMaxWidth(),
            enabled = !providerBusy,
            loading = state.isSubmitting,
            trailingArrow = true,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = stringResource(R.string.auth_new_here), style = GiftiaryType.body, color = colors.textSecondary)
            GiftiaryTextAction(
                text = stringResource(R.string.auth_go_to_create_account),
                onClick = onCreateAccount,
                underline = true,
                enabled = !state.isSubmitting && !providerBusy,
            )
        }
    }
}

@PreviewLightDark
@GiftiaryAdaptivePreviews
@Composable
private fun SignInPreview() {
    GiftiaryTheme {
        SignInContent(
            state = CredentialsUiState(email = "anna@example.com"),
            onEmailChange = {},
            onPasswordChange = {},
            onSubmit = {},
            onCreateAccount = {},
            onForgotPassword = {},
            providers = AuthProvider.entries,
            providerState = ProviderSignInState.Idle,
            onProvider = {},
        )
    }
}

/**
 * The header beside the corner gift, as on the board, while every word of the title fits there;
 * at the smaller title size if only that fits, as "Giftiaryben" on a narrow phone, so the form
 * still fits the screen. When neither does (large text), the header starts below the gift at full
 * width instead, so no word is split and nothing runs under it.
 */
@Composable
private fun SignInHeader(title: String, subtitle: String) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val measurer = rememberTextMeasurer()
        val besideArt = maxWidth - SIGN_IN_ART_CLEARANCE
        val density = LocalDensity.current
        fun longestWord(style: TextStyle) = with(density) {
            title.split(' ').maxOf { measurer.measure(it, style, softWrap = false).size.width }.toDp()
        }
        val titleStyle = GiftiaryType.screenTitle.takeIf { longestWord(GiftiaryType.display) > besideArt } ?: GiftiaryType.display
        GiftiaryTaskHeader(
            title = title,
            subtitle = subtitle,
            onBack = null,
            titleStyle = titleStyle,
            modifier = if (longestWord(titleStyle) <= besideArt) {
                Modifier.padding(end = SIGN_IN_ART_CLEARANCE)
            } else {
                Modifier.padding(top = SIGN_IN_ART_DEPTH)
            },
        )
    }
}

/** How far the large corner gift of a decorated page reaches in from the page's gutter. */
internal val SIGN_IN_ART_CLEARANCE = 120.dp

/** How far it reaches down below the page's top padding. */
internal val SIGN_IN_ART_DEPTH = 190.dp
