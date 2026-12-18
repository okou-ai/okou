import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { Command } from "commander";
import { array, string, uuid } from "zod";
import {
  MAIL_DRAFT_BATCH_DEFAULT_TITLE,
  MAIL_DRAFT_BATCH_TITLE_LIMIT,
  mailDraftBatchSchema,
} from "@okouai/core/mail-draft-batch";

import {
  getClientConfig,
  handleError,
} from "../../lib/api/core/client-factory";
import {
  createMailDraftBatch,
  linkMailDraft,
} from "../../lib/api/domains/mail";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { printLinkInstruction } from "../shared/action-link-instruction";
import {
  currentChatThreadId,
  GMAIL_CONNECTION_HELP,
  gmailLinkConnectionId,
  mailLinkInput,
  parseMailProvider,
} from "./shared";

interface BatchSendOptions {
  readonly provider?: string;
  readonly connectionId?: string;
  readonly title: string;
  readonly json?: boolean;
}

const inputIdsSchema = array(string().trim().min(1)).min(1);
const titleSchema = string().trim().min(1).max(MAIL_DRAFT_BATCH_TITLE_LIMIT);

export const batchSendCommand = new Command()
  .name("batch-send")
  .description(
    "Prepare one review card for multiple email drafts; never sends email",
  )
  .argument(
    "<draft-ids...>",
    "Okou draft UUIDs, or provider draft IDs with --provider",
  )
  .option(
    "--provider <provider>",
    "Link raw provider draft IDs: gmail or outlook",
  )
  .option("--connection-id <uuid>", GMAIL_CONNECTION_HELP)
  .option(
    "--title <title>",
    "Batch review title (up to 120 characters)",
    MAIL_DRAFT_BATCH_DEFAULT_TITLE,
  )
  .option(
    "--json",
    "Output the batch review URL and resolved draft IDs as JSON",
  )
  .addHelpText(
    "after",
    `
Examples:
  okou mail batch-send <okou-draft-uuid-1> <okou-draft-uuid-2>
  okou mail batch-send r-draft-1 r-draft-2 --provider gmail --title "Partner follow-ups"
  okou mail batch-send <outlook-draft-id-1> <outlook-draft-id-2> --provider outlook --json

Notes:
  - Pass all drafts for one review together. More rows appear as the reviewer scrolls. Selection includes drafts throughout the batch.
  - Duplicate draft IDs are removed in their original order.
  - Without --provider, every argument must be an existing Okou draft UUID.
  - With --provider, existing provider drafts are linked using the current Chat account.
  - With multiple Gmail connections, use --connection-id for drafts from the same account. See okou mail link --help for account lookup. For different accounts, link each draft separately and pass the Okou draft UUIDs.
  - Returns one review URL, not one link per email. Return it on its own line and end the turn.
  - This command does not create, update, delete or send provider emails.
  - The user reviews live draft state, selects emails and confirms sending in the review UI.
  - Revise the same provider drafts in place and reuse the existing batch URL.`,
  )
  .action(
    withErrorHandler(async (draftIds: string[], opts: BatchSendOptions) => {
      const threadId = currentChatThreadId();
      const input = inputIdsSchema.safeParse(draftIds);
      const title = titleSchema.safeParse(opts.title);
      if (!input.success || !title.success) {
        throw new Error(
          "Supply at least one nonempty draft ID and a title of 1–120 characters.",
        );
      }
      const provider =
        opts.provider === undefined
          ? undefined
          : parseMailProvider(opts.provider);
      const connectionId = gmailLinkConnectionId(provider, opts.connectionId);
      if (
        provider === undefined &&
        !array(uuid()).safeParse(input.data).success
      ) {
        throw new Error("Without --provider, pass only Okou draft UUIDs.", {
          cause: new Error(
            "For raw Gmail or Outlook draft IDs, specify --provider gmail or --provider outlook.",
          ),
        });
      }
      const client = initClient(
        featureSwitchesContract,
        await getClientConfig(),
      );
      const features = await client.enabled({});
      if (features.status !== 200) {
        handleError(features, "Unable to verify batch email access.");
      }
      if (!features.body.enabled.includes(FeatureSwitchKey.MailBatchSend)) {
        throw new Error(
          "Batch email review is not available for this account.",
        );
      }
      const resolvedIds: string[] = [];
      for (const draftId of new Set(input.data)) {
        if (provider === undefined) {
          resolvedIds.push(draftId);
          continue;
        }
        const result = await linkMailDraft(
          mailLinkInput(threadId, provider, draftId, connectionId),
        );
        resolvedIds.push(result.mailDraftId);
      }
      const batch = mailDraftBatchSchema.parse({
        mailDraftIds: resolvedIds,
        title: title.data,
      });
      // The stored batch keeps the URL short: an agent repeating every member
      // ID in its reply can corrupt one and silently drop that email.
      const { batchId, batchUrl } = await createMailDraftBatch({
        threadId,
        ...batch,
      });
      if (opts.json) {
        console.log(JSON.stringify({ batchUrl, batchId, ...batch }, null, 2));
        return;
      }
      console.log(batchUrl);
      printLinkInstruction({
        ownLine: true,
        endTurn: true,
        note: "The drafts remain editable; no emails have been sent. Let the user review and send the selected emails.",
      });
    }),
  );
