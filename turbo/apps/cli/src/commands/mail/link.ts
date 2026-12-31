import { approvalGuidance } from "../../lib/approval";
import { trustedActionUrl } from "../../lib/api/domains/chat-actions";
import { workflowTerms } from "../../lib/workflow-terms";
import { workspaceMcpOnly } from "../../lib/okou-env";
import { Command, Option } from "commander";

import { linkMailDraft } from "../../lib/api/domains/mail";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  CALLBACK_PROMPT_GUIDANCE,
  CALLBACK_PROMPT_MAX_LENGTH,
  connectorActionCallbackAvailable,
  resolveActionCallback,
} from "../connector/action-url";
import { printLinkInstruction } from "../shared/action-link-instruction";
import {
  currentChatThreadId,
  GMAIL_CONNECTION_HELP,
  MAIL_REVIEW_URL_HELP,
  gmailLinkConnectionId,
  mailLinkInput,
  parseMailProvider,
} from "./shared";

const callbackPromptOption = new Option(
  "--callback-prompt <prompt>",
  `Start the next web chat round with this prompt after the user sends the email (max ${CALLBACK_PROMPT_MAX_LENGTH} characters)`,
);
const callbackPromptAvailable = connectorActionCallbackAvailable();
if (!callbackPromptAvailable) {
  callbackPromptOption.hideHelp();
}
const callbackPromptNotes = callbackPromptAvailable
  ? `  - --callback-prompt remains available for nonstandard callers, but the standard web email handoff must omit it\n  - ${CALLBACK_PROMPT_GUIDANCE}\n`
  : "";

export const linkCommand = new Command()
  .name("link")
  .addHelpText("after", approvalGuidance["email.review"])
  .description(
    "Link an existing Gmail or Outlook draft to the current web chat",
  )
  .argument("<draft-id>", "Gmail draft ID or Outlook message ID")
  .option("--provider <provider>", "Mail provider: gmail or outlook", "gmail")
  .option("--connection-id <uuid>", GMAIL_CONNECTION_HELP)
  .addOption(callbackPromptOption)
  .addHelpText("after", () => {
    return `
Examples:
  okou mail link r-test-draft
  okou mail link <outlook-message-id> --provider outlook

Notes:
  - With multiple Gmail connections, pass --connection-id for the account that created the draft. Use its connectionId from ${workspaceMcpOnly() ? "okou mcp list --json for the connector used for create_draft" : "okou mail connect gmail --json for legacy Gmail or okou mcp list --json for Gmail"}. Never guess or try another account.
  - Gmail: ${workspaceMcpOnly() ? "Use the official Gmail tool create_draft with all attachments. For revisions, provide the revised text and ask the user to edit the same draft in Gmail to preserve attachments. Do not recreate it. If a file cannot be accessed, ask the user to attach it here or finish editing in Gmail. Wait for user confirmation before continuing. Never send directly or use REST." : "use the Gmail skill and GMAIL_TOKEN. Read GET /gmail/v1/users/me/settings/sendAs before composing. Match From or use the default. Append its HTML signature exactly once with a readable plain-text equivalent. Use multipart/alternative, HTML paragraphs and one logical line per plain-text paragraph. Use RFC822 media upload for attachments. Revise via PUT on the same draft."}
  - Outlook: use outlook-mail (OUTLOOK_MAIL_TOKEN), never microsoft-365. Send X-Okou-Connector-Intent: outlook-mail and Prefer: IdType="ImmutableId" on every Graph v1.0 request. Create via /me/messages or createReply/createReplyAll, then PATCH the same draft. Use HTML paragraphs. Attachments under 3 MB use /attachments, larger ones use upload sessions. Never import Gmail signatures.
  - Web chat users send their own email. Never send directly, including via batch requests. A 202 response does not prove delivery.
  - Links an existing provider draft; it does not create, update, or send email.
  - For each review, run okou mail link with the provider draft ID. For revisions, use the same draft ID in the original chat.
  - For multiple drafts, read okou mail batch-send --help and prepare one review for the batch.
  - ${MAIL_REVIEW_URL_HELP} Tell the user the draft remains editable and end the turn so they can review and send it.
  - For the standard web email handoff, do not add a mail callback prompt
${callbackPromptNotes}  - Never assume the user sent it; verify the provider reports the email as sent (Gmail: the SENT label on the message in the original thread. Outlook: isDraft=false and sentDateTime on the immutable ID).
  - For Gmail reply tracking check for existing automations first. Read okou ${workflowTerms.command} guide. Only after user agreement add a gmail-new-message trigger scoped to the correspondent and subject. Follow-ups remain drafts. This trigger does not monitor Outlook.`;
  })
  .action(
    withErrorHandler(
      async (
        draftId: string,
        opts: {
          callbackPrompt?: string;
          provider: string;
          connectionId?: string;
        },
      ) => {
        const threadId = currentChatThreadId();
        const callback =
          opts.callbackPrompt === undefined
            ? undefined
            : resolveActionCallback(opts.callbackPrompt);
        const provider = parseMailProvider(opts.provider);
        const connectionId = gmailLinkConnectionId(provider, opts.connectionId);
        const result = await linkMailDraft({
          ...mailLinkInput(threadId, provider, draftId, connectionId),
          resumePrompt: callback?.prompt,
        });
        const reviewUrl = await trustedActionUrl(result.mailDraftUrl);
        console.log(
          `Example reply:\n\nYour email draft is ready to review and send.\n\n${reviewUrl}`,
        );
        printLinkInstruction(
          opts.callbackPrompt !== undefined
            ? { callback: true, ownLine: true }
            : {
                ownLine: true,
                endTurn: true,
                note: "The draft remains editable; no email has been sent.",
              },
        );
      },
    ),
  );
