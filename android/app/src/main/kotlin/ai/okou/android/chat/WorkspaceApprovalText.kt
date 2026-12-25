package ai.okou.android.chat

private val introduction =
    Regex("""^(?:To answer your request, )?(?:[Tt]his agent|[Tt]he agents?) (wants?|needs?) """)
private val externalSender = Regex("""Okou wants to read \*\*"(.+)"\*\* from an external user\.""")
private val externalResults =
    Regex("""Okou needs permission to read \*\*([0-9]+) external items\*\*: \*\*"(.+)"\*\*\.""")
private const val GmailPolicyMessage =
    "Okou needs your permission to read content from outside its approved list based on your organization's policy."

// Only rewrite the provider's introduction. Subjects, recipients and draft bodies are data.
internal fun approvalPrompt(text: String): String {
    val intro = introduction.find(text) ?: return text
    val verb = if (intro.groupValues[1].startsWith("want")) "wants" else "needs"
    val message = text.replaceRange(intro.range, "Okou $verb ")
    return if ('\n' !in message && message.endsWith(". Do you want to allow this?"))
        message.removeSuffix(" Do you want to allow this?")
    else message
}

internal sealed interface GmailApprovalReason {
    data object Policy : GmailApprovalReason

    data class ExternalSender(val subject: String) : GmailApprovalReason

    data class ExternalResults(val subjects: List<String>) : GmailApprovalReason

    data class Message(val text: String) : GmailApprovalReason
}

internal fun gmailApprovalReason(tool: String, message: String): GmailApprovalReason {
    val text = approvalPrompt(message)
    if (text.replace('’', '\'') == GmailPolicyMessage) return GmailApprovalReason.Policy
    if (tool == "get_thread" || tool == "get_message") {
        externalSender.matchEntire(text)?.let {
            return GmailApprovalReason.ExternalSender(it.groupValues[1])
        }
    }
    if (tool == "search_threads") {
        externalResults.matchEntire(text)?.let {
            val (count, list) = it.destructured
            val subjects = list.split("\"**, **\"")
            // A partial list or extra policy text must stay visible.
            if (
                subjects.size == count.toIntOrNull() &&
                    subjects.all { subject ->
                        subject.isNotEmpty() && "\"**" !in subject && "**\"" !in subject
                    }
            ) {
                return GmailApprovalReason.ExternalResults(subjects)
            }
        }
    }
    return GmailApprovalReason.Message(text)
}
