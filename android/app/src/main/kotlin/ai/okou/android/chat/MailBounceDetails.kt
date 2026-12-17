package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.api.generated.MailDraftResponseMailDraftBouncesItemReason as BounceReason
import ai.okou.android.okouAnimateContentSize
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
internal fun MailBounceDetails(draft: MailDraft) {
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
                    R.plurals.mail_review_bounce_all,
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
            TextButton(onClick = { expanded = !expanded }) {
                Text(
                    when {
                        expanded -> stringResource(R.string.mail_review_bounce_show_less)
                        all -> stringResource(R.string.mail_review_bounce_show_addresses)
                        else ->
                            pluralStringResource(
                                R.plurals.mail_review_bounce_more,
                                remaining,
                                remaining,
                            )
                    },
                )
            }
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
private fun BounceLine(label: String, reason: BounceReason?) {
    Text(
        if (reason == null) label
        else
            stringResource(
                R.string.conversation_feedback_pair,
                label,
                stringResource(reason.label()),
            ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}

@StringRes
private fun BounceReason.label(): Int =
    when (this) {
        BounceReason.ADDRESS_NOT_FOUND -> R.string.mail_review_bounce_address_not_found
        BounceReason.DOMAIN_NOT_FOUND -> R.string.mail_review_bounce_domain_not_found
        BounceReason.MAILBOX_FULL -> R.string.mail_review_bounce_mailbox_full
        BounceReason.REJECTED -> R.string.mail_review_bounce_rejected
        BounceReason.SENDING_LIMIT -> R.string.mail_review_bounce_sending_limit
        BounceReason.UNDELIVERABLE -> R.string.mail_review_bounce_undeliverable
    }
