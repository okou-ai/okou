package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.mail.R as MailR
import ai.okou.android.okouAnimateContentSize
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
fun MailBounceDetails(draft: MailDraft) {
    val failures = draft.bounces.orEmpty()
    if (failures.isEmpty()) return

    val fold = failures.size > 3
    val all =
        fold &&
            draft.detailAvailable &&
            remember(draft) {
                val recipients =
                    (draft.to + draft.cc + draft.bcc).mapTo(mutableSetOf()) { it.lowercase() }
                recipients.isNotEmpty() &&
                    recipients == failures.mapTo(mutableSetOf()) { it.recipient.lowercase() }
            }
    val visible =
        when {
            all -> 0
            fold -> 2
            else -> failures.size
        }
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.okouAnimateContentSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (all) {
            val common =
                failures.first().reason.takeIf { reason -> failures.all { it.reason == reason } }
            BounceLine(
                pluralStringResource(
                    MailR.plurals.mail_review_bounce_all,
                    failures.size,
                    failures.size,
                ),
                common,
            )
        }
        for (index in 0 until visible) {
            val failure = failures[index]
            BounceLine(failure.recipient, failure.reason)
        }
        if (fold) {
            val remaining = failures.size - visible
            OkouActionButton(
                label =
                    when {
                        expanded -> stringResource(MailR.string.mail_review_bounce_show_less)
                        all -> stringResource(MailR.string.mail_review_bounce_show_addresses)
                        else ->
                            pluralStringResource(
                                MailR.plurals.mail_review_bounce_more,
                                remaining,
                                remaining,
                            )
                    },
                onClick = { expanded = !expanded },
                treatment = OkouActionTreatment.Text,
            )
            if (expanded) {
                for (index in visible until failures.size) {
                    val failure = failures[index]
                    BounceLine(failure.recipient, failure.reason)
                }
            }
        }
    }
}

@Composable
private fun BounceLine(label: String, reason: MailDraftBounceReason?) {
    Text(
        if (reason == null) label
        else
            stringResource(
                UiR.string.artifact_metadata,
                label,
                stringResource(reason.label()),
            ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}

@StringRes
private fun MailDraftBounceReason.label(): Int =
    when (this) {
        MailDraftBounceReason.ADDRESS_NOT_FOUND -> MailR.string.mail_review_bounce_address_not_found
        MailDraftBounceReason.DOMAIN_NOT_FOUND -> MailR.string.mail_review_bounce_domain_not_found
        MailDraftBounceReason.MAILBOX_FULL -> MailR.string.mail_review_bounce_mailbox_full
        MailDraftBounceReason.REJECTED -> MailR.string.mail_review_bounce_rejected
        MailDraftBounceReason.SENDING_LIMIT -> MailR.string.mail_review_bounce_sending_limit
        MailDraftBounceReason.UNDELIVERABLE -> MailR.string.mail_review_bounce_undeliverable
    }
