package app.giftiary.presentation.settings

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.giftiary.BuildConfig
import app.giftiary.R
import app.giftiary.domain.repository.AccountDeletionFailure
import app.giftiary.presentation.components.GiftiaryDivider
import app.giftiary.presentation.components.GiftiaryRow
import app.giftiary.presentation.components.GiftiaryTaskHeader
import app.giftiary.presentation.components.GiftiaryTextAction
import app.giftiary.presentation.components.giftiaryReadableWidth
import app.giftiary.presentation.home.ReminderCardActions
import app.giftiary.presentation.home.ReminderCardState
import app.giftiary.presentation.home.ReminderCardViewModel
import app.giftiary.presentation.home.rememberReminderCardActions
import app.giftiary.presentation.theme.GiftiaryShapes
import app.giftiary.presentation.theme.GiftiarySpacing
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.presentation.theme.GiftiaryType

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    reminders: ReminderCardViewModel,
    onBack: (() -> Unit)?,
    onSignOut: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val reminderState by reminders.settingsState.collectAsStateWithLifecycle()
    SettingsContent(
        state = state,
        email = viewModel.email,
        reminderState = reminderState,
        reminderActions = rememberReminderCardActions(reminders),
        actions = SettingsActions(
            onBack = onBack,
            onSignOut = onSignOut,
            onDeleteAccount = viewModel::onDeleteAccount,
            onDeleteAccountDismiss = viewModel::onDeleteAccountDismiss,
            onDeleteAccountConfirm = viewModel::onDeleteAccountConfirm,
        ),
    )
}

class SettingsActions(
    val onBack: (() -> Unit)?,
    val onSignOut: () -> Unit,
    val onDeleteAccount: () -> Unit,
    val onDeleteAccountDismiss: () -> Unit,
    val onDeleteAccountConfirm: () -> Unit,
)

/**
 * The approved Settings board's groups, holding what Giftiary has: occasion reminders, the privacy
 * policy, sharing the app, feedback, the version, and the account. The name others see is edited from Profile.
 */
@Composable
fun SettingsContent(
    state: SettingsUiState,
    email: String?,
    reminderState: ReminderCardState,
    reminderActions: ReminderCardActions,
    actions: SettingsActions,
    modifier: Modifier = Modifier,
) {
    Scaffold(modifier = modifier, containerColor = GiftiaryTheme.colors.background) { contentPadding ->
        // Deleting the account replaces Settings rather than covering it, so nothing else is in reach.
        state.deleteDialog?.let {
            DeleteAccountPage(it, actions, Modifier.padding(contentPadding))
            return@Scaffold
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .verticalScroll(rememberScrollState())
                .giftiaryReadableWidth()
                .padding(horizontal = GiftiarySpacing.taskGutter, vertical = GiftiarySpacing.browseGutter),
        ) {
            GiftiaryTaskHeader(title = stringResource(R.string.settings_title), subtitle = null, onBack = actions.onBack, eyebrow = null)
            if (reminderState != ReminderCardState.Hidden) {
                Group(stringResource(R.string.settings_notifications))
                ReminderRow(reminderState, reminderActions)
            }
            Group(stringResource(R.string.settings_privacy_data))
            PrivacyPolicyLink()
            GiftiaryDivider()
            TermsLink()
            Group(stringResource(R.string.settings_about))
            ShareAppRow()
            GiftiaryDivider()
            FeedbackRow()
            GiftiaryDivider()
            SettingsRow(
                title = stringResource(R.string.settings_version),
                trailing = { Text(text = BuildConfig.VERSION_NAME, style = GiftiaryType.body, color = GiftiaryTheme.colors.textPrimary) },
            )
            Group(stringResource(R.string.settings_account))
            SettingsRow(
                title = stringResource(R.string.auth_sign_out),
                supporting = email?.let { stringResource(R.string.settings_signed_in_as, it) },
                onClick = actions.onSignOut,
            )
            GiftiaryDivider()
            SettingsRow(
                title = stringResource(R.string.settings_delete_account),
                supporting = stringResource(R.string.settings_delete_account_detail),
                onClick = actions.onDeleteAccount,
            )
        }
    }
}

@Composable
private fun Group(title: String) {
    Text(
        text = title.uppercase(),
        modifier = Modifier
            .padding(top = GiftiarySpacing.xxl, bottom = GiftiarySpacing.xs)
            .semantics { heading() },
        style = GiftiaryType.wordmark,
        color = GiftiaryTheme.colors.textLabel,
    )
}

@Composable
private fun SettingsRow(
    title: String,
    supporting: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    GiftiaryRow(
        title = title,
        supporting = supporting?.let { { SettingsSupportingText(it) } },
        trailing = trailing,
        titleStyle = GiftiaryType.contentTitle,
        contentPadding = PaddingValues(vertical = GiftiarySpacing.l),
        onClick = onClick,
    )
}

@Composable
private fun SettingsSupportingText(text: String) {
    Text(text = text, style = GiftiaryType.bodySmall, color = GiftiaryTheme.colors.textSecondary)
}

/**
 * Daily occasion reminders as the board's switch. On means the user asked for them; when Android
 * has not allowed or has switched off notifications, that is said under it with the way to fix it.
 */
@Composable
private fun ReminderRow(state: ReminderCardState, actions: ReminderCardActions) {
    val colors = GiftiaryTheme.colors
    val on = state != ReminderCardState.Off
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(value = on, role = Role.Switch, onValueChange = { if (it) actions.onTurnOn() else actions.onTurnOff() })
                .padding(vertical = GiftiarySpacing.l),
            horizontalArrangement = Arrangement.spacedBy(GiftiarySpacing.l),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(text = stringResource(R.string.reminder_channel_name), style = GiftiaryType.contentTitle, color = colors.textPrimary)
                SettingsSupportingText(
                    stringResource(
                        when (state) {
                            ReminderCardState.On -> R.string.reminder_card_on
                            ReminderCardState.NeedsPermission -> R.string.reminder_card_needs_permission
                            ReminderCardState.Blocked -> R.string.reminder_card_blocked
                            ReminderCardState.Off, ReminderCardState.Hidden -> R.string.reminder_card_off
                        },
                    ),
                )
            }
            Switch(
                checked = on,
                onCheckedChange = null,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = colors.background,
                    checkedTrackColor = colors.support,
                    checkedBorderColor = colors.support,
                    uncheckedThumbColor = colors.textMuted,
                    uncheckedTrackColor = colors.background,
                    uncheckedBorderColor = colors.borderStrong,
                ),
            )
        }
        if (state == ReminderCardState.NeedsPermission || state == ReminderCardState.Blocked) {
            Row(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                horizontalArrangement = Arrangement.spacedBy(GiftiarySpacing.l),
            ) {
                if (state == ReminderCardState.NeedsPermission) {
                    GiftiaryTextAction(text = stringResource(R.string.reminder_allow), onClick = actions.onAllow, underline = true)
                }
                GiftiaryTextAction(text = stringResource(R.string.reminder_open_settings), onClick = actions.onOpenSettings, underline = true)
            }
        }
    }
}

/**
 * Offers Giftiary's website to whoever the user picks, through Android's share sheet. Only the
 * invitation and the address go with it, nothing about the user or their data, and nothing is sent
 * from here, so it works offline too. Opening the share sheet is not taken to mean anything was shared.
 */
@Composable
internal fun ShareAppRow() {
    val context = LocalContext.current
    val title = stringResource(R.string.settings_share_app)
    val text = stringResource(R.string.share_app_text, stringResource(R.string.share_app_url))
    val noApp = stringResource(R.string.share_app_no_app)
    SettingsRow(
        title = title,
        supporting = stringResource(R.string.settings_share_app_detail),
        onClick = {
            try {
                context.startActivity(shareAppIntent(text, title))
            } catch (_: ActivityNotFoundException) {
                // Not an app error, but the tap must not look broken either.
                Toast.makeText(context, noApp, Toast.LENGTH_SHORT).show()
            }
        },
    )
}

/** Android's share sheet for plain [text], with no app chosen in advance. */
internal fun shareAppIntent(text: String, chooserTitle: String): Intent = Intent.createChooser(
    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text),
    chooserTitle,
)

/**
 * Opens a new email to the published support address in the user's mail app, with only a subject
 * and a short prompt: nothing about the user or the device is added, and nothing is sent until they
 * send it themselves. The address is always readable under the title; without a mail app it can
 * also be copied, but only when the user asks for it.
 */
@Composable
internal fun FeedbackRow() {
    val context = LocalContext.current
    val address = stringResource(R.string.feedback_address)
    val subject = stringResource(R.string.feedback_subject)
    val body = stringResource(R.string.feedback_body)
    val noApp = stringResource(R.string.feedback_no_app)
    val copied = stringResource(R.string.feedback_address_copied)
    var noMailApp by rememberSaveable { mutableStateOf(false) }
    Column {
        SettingsRow(
            title = stringResource(R.string.settings_feedback),
            supporting = stringResource(R.string.settings_feedback_detail, address),
            onClick = {
                try {
                    context.startActivity(feedbackIntent(address, subject, body))
                } catch (_: ActivityNotFoundException) {
                    noMailApp = true
                    Toast.makeText(context, noApp, Toast.LENGTH_LONG).show()
                }
            },
        )
        if (noMailApp) {
            GiftiaryTextAction(
                text = stringResource(R.string.feedback_copy_address),
                onClick = {
                    context.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(address, address))
                    // From Android 13 the system confirms a copy itself.
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.padding(bottom = GiftiarySpacing.s),
                underline = true,
            )
        }
    }
}

/** An email to [address] only: SENDTO with a mailto address, so only mail apps offer to handle it. */
internal fun feedbackIntent(address: String, subject: String, body: String): Intent = Intent(
    Intent.ACTION_SENDTO,
    "mailto:${Uri.encode(address, "@")}?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}".toUri(),
)

/** Opens the published privacy policy in the browser, in the app's language. */
@Composable
internal fun PrivacyPolicyLink(modifier: Modifier = Modifier) =
    WebPageLink(stringResource(R.string.settings_privacy_policy), stringResource(R.string.settings_privacy_policy_url), modifier)

/** Opens the published Terms of Service in the browser, in the app's language. */
@Composable
internal fun TermsLink(modifier: Modifier = Modifier) =
    WebPageLink(stringResource(R.string.settings_terms), stringResource(R.string.settings_terms_url), modifier)

@Composable
private fun WebPageLink(title: String, url: String, modifier: Modifier = Modifier) {
    val uriHandler = LocalUriHandler.current
    GiftiaryRow(
        title = title,
        modifier = modifier,
        trailing = {
            Icon(
                painter = painterResource(R.drawable.ic_open_link),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = GiftiaryTheme.colors.textLabel,
            )
        },
        titleStyle = GiftiaryType.contentTitle,
        contentPadding = PaddingValues(vertical = GiftiarySpacing.l),
        // Without a browser there is nothing to open it in; that is not an app error.
        onClick = { runCatching { uriHandler.openUri(url) } },
    )
}

/**
 * Deleting the account, as its own page in place of Settings: what goes, then the one destructive
 * action, outlined in coral so it never reads as a save, and Cancel. Once the deletion runs it cannot
 * be stopped, so back and Cancel are gone while it does. It ends by finishing, when the app leaves
 * Settings, or by failing, which is said here; deleting again then tries again.
 */
@Composable
private fun DeleteAccountPage(dialog: DeleteAccountDialog, actions: SettingsActions, modifier: Modifier = Modifier) {
    val colors = GiftiaryTheme.colors
    // Back cancels, as Cancel does; while the deletion runs the view model ignores it.
    BackHandler(onBack = actions.onDeleteAccountDismiss)
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .giftiaryReadableWidth()
            .padding(horizontal = GiftiarySpacing.taskGutter, vertical = GiftiarySpacing.browseGutter),
    ) {
        GiftiaryTaskHeader(
            title = stringResource(R.string.settings_delete_account_title),
            subtitle = null,
            onBack = if (dialog.deleting) null else actions.onDeleteAccountDismiss,
            eyebrow = null,
        )
        Text(
            text = stringResource(R.string.settings_delete_account_message),
            modifier = Modifier.padding(top = GiftiarySpacing.l),
            style = GiftiaryType.body,
            color = colors.textPrimary,
        )
        if (dialog.failure != null) {
            Text(
                text = stringResource(
                    when (dialog.failure) {
                        AccountDeletionFailure.NETWORK -> R.string.sharing_network_error
                        // Not thrown: a deletion whose outcome is unknown is settled on the gate.
                        AccountDeletionFailure.SERVER, AccountDeletionFailure.UNCONFIRMED, AccountDeletionFailure.UNVERIFIABLE ->
                            R.string.sharing_server_error
                    },
                ),
                modifier = Modifier
                    .padding(top = GiftiarySpacing.l)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                style = GiftiaryType.body,
                color = colors.primaryActionText,
            )
        }
        DeleteAccountButton(
            deleting = dialog.deleting,
            onClick = actions.onDeleteAccountConfirm,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = GiftiarySpacing.xxl),
        )
        if (!dialog.deleting) {
            GiftiaryTextAction(
                text = stringResource(R.string.action_cancel),
                onClick = actions.onDeleteAccountDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = GiftiarySpacing.s),
            )
        }
    }
}

@Composable
private fun DeleteAccountButton(deleting: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = GiftiaryTheme.colors
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        enabled = !deleting,
        shape = GiftiaryShapes.button,
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = colors.primaryActionText,
            disabledContentColor = colors.primaryActionText,
        ),
        border = BorderStroke(1.5.dp, colors.primaryActionText),
        contentPadding = PaddingValues(GiftiarySpacing.l),
    ) {
        if (deleting) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.primaryActionText, strokeWidth = 2.dp)
        } else {
            Icon(painterResource(R.drawable.ic_delete), contentDescription = null, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(GiftiarySpacing.s))
        Text(text = stringResource(R.string.settings_delete_account), style = GiftiaryType.actionLarge)
    }
}

@Preview
@Composable
private fun SettingsPreview() {
    GiftiaryTheme {
        SettingsContent(
            state = SettingsUiState(),
            email = "anna@example.com",
            reminderState = ReminderCardState.On,
            reminderActions = ReminderCardActions({}, {}, {}, {}),
            actions = SettingsActions({}, {}, {}, {}, {}),
        )
    }
}
