package ai.okou.android.auth

import ai.okou.android.BuildConfig
import ai.okou.android.R
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouAccountRow
import ai.okou.android.designsystem.components.listsandrows.OkouInsetGroup
import ai.okou.android.designsystem.foundations.OkouAvatarSize
import ai.okou.android.openMailLink
import ai.okou.android.openWebLink
import ai.okou.android.readInstalledVersion
import ai.okou.android.settings.WorkspaceCardIcon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

private const val SupportEmail = "contact@okou.ai"
private const val SecurityUrl = "https://www.okou.ai/en/security"

/**
 * The person at the top of Settings, as iOS draws the account: the 40 dp photo, the name, and the
 * email under it. An account without a name leads with its email.
 */
@Composable
internal fun SettingsProfileCard(account: NativeAccount?) {
    val name = account?.name?.takeIf(String::isNotBlank)
    OkouInsetGroup {
        OkouAccountRow(
            title = name ?: account?.email ?: stringResource(R.string.settings_signed_in),
            detail = account?.email.takeIf { name != null },
        ) {
            AccountAvatar(account, OkouAvatarSize.account)
        }
    }
}

/** iOS "Open Okou on web": the whole product in the browser, not a page inside the app. */
@Composable
internal fun OpenOnWebRow(onFailure: (String) -> Unit) {
    SettingsRow(
        stringResource(R.string.settings_open_web),
        leading = { WorkspaceCardIcon(UiR.drawable.okou_ic_open_in_new) },
        onClick = openInBrowser(BuildConfig.WEB_ORIGIN, onFailure),
        showChevron = false,
    )
}

/** iOS "Support": how to reach Okou, its security page, and the version to quote. */
@Composable
internal fun SettingsSupportRows(onFailure: (String) -> Unit) {
    val context = LocalContext.current
    val mailUnavailable = stringResource(UiR.string.mail_app_unavailable)
    val version = remember(context) { readInstalledVersion(context) }
    SettingsRow(
        stringResource(R.string.settings_contact_support),
        leading = { SettingsIcon(R.drawable.ic_life_buoy) },
        value = SupportEmail,
        valueMaxWidth = 192.dp,
        onClick = {
            if (!openMailLink(context, "mailto:$SupportEmail")) {
                onFailure(mailUnavailable)
            }
        },
        showChevron = false,
    )
    SettingsDivider()
    SettingsRow(
        stringResource(R.string.settings_security_privacy),
        leading = { SettingsIcon(R.drawable.ic_verified_user) },
        onClick = openInBrowser(SecurityUrl, onFailure),
        trailingIcon = UiR.drawable.okou_ic_open_in_new,
    )
    SettingsDivider()
    SettingsRow(
        stringResource(R.string.settings_version),
        leading = { SettingsIcon(MediaR.drawable.okou_ic_info) },
        value = "${version.name} (${version.code})",
        valueMaxWidth = 192.dp,
    )
}

@Composable
private fun openInBrowser(url: String, onFailure: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val browserUnavailable = stringResource(UiR.string.browser_unavailable)
    return {
        if (!openWebLink(context, url)) {
            onFailure(browserUnavailable)
        }
    }
}
