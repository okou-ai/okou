import {
  listCampaignEmailsQuerySchema,
  updateCampaignEmailInputSchema,
  upsertCampaignEmailsInputSchema,
} from "@okouai/api-contracts/contracts/campaign";
import { Command } from "commander";

import {
  listCampaignEmails,
  updateCampaignEmail,
  upsertCampaignEmails,
} from "../../lib/api/domains/campaign";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { readJsonInput } from "./shared";

interface ListEmailsOptions {
  readonly contactId?: string;
  readonly tab?: string;
  readonly json?: boolean;
}

interface JsonInputOptions {
  readonly file?: string;
  readonly stdin?: boolean;
  readonly json?: boolean;
}

const listEmailsCommand = new Command()
  .name("list")
  .description(
    "List campaign email sequence rows joined with mail draft status",
  )
  .argument("<campaignId>", "Campaign UUID")
  .option("--contact-id <uuid>", "Filter by contact UUID")
  .option(
    "--tab <tab>",
    "Filter by tab: all | drafts | queued | sent | replied",
  )
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(async (campaignId: string, opts: ListEmailsOptions) => {
      const query = listCampaignEmailsQuerySchema.parse({
        ...(opts.contactId ? { contactId: opts.contactId } : {}),
        ...(opts.tab ? { tab: opts.tab } : {}),
      });
      const result = await listCampaignEmails(campaignId, query);
      console.log(JSON.stringify(result, null, 2));
    }),
  );

const upsertEmailsCommand = new Command()
  .name("upsert")
  .description(
    "Bind step-0 mail_drafts or save pre-generated follow-up email steps",
  )
  .argument("<campaignId>", "Campaign UUID")
  .option("--file <path>", "Read JSON emails payload from file")
  .option("--stdin", "Read JSON emails payload from stdin")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(async (campaignId: string, opts: JsonInputOptions) => {
      const raw = await readJsonInput(opts);
      const normalized = Array.isArray(raw) ? { emails: raw } : raw;
      const payload = upsertCampaignEmailsInputSchema.parse(normalized);
      const result = await upsertCampaignEmails(campaignId, payload);
      if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
        return;
      }
      console.log(
        `Saved campaign emails (${result.counts.all} total: ${result.counts.drafts} drafts, ${result.counts.queued} queued, ${result.counts.sent} sent, ${result.counts.replied} replied).`,
      );
    }),
  );

const updateEmailCommand = new Command()
  .name("update")
  .description("Update a campaign email's copy, delay, schedule, or skip state")
  .argument("<campaignId>", "Campaign UUID")
  .argument("<emailId>", "Campaign email UUID")
  .option("--file <path>", "Read JSON patch from file")
  .option("--stdin", "Read JSON patch from stdin")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(
      async (campaignId: string, emailId: string, opts: JsonInputOptions) => {
        const raw = await readJsonInput(opts);
        const payload = updateCampaignEmailInputSchema.parse(raw);
        const result = await updateCampaignEmail(campaignId, emailId, payload);
        console.log(JSON.stringify(opts.json ? result : result.email, null, 2));
      },
    ),
  );

export const campaignEmailsCommand = new Command()
  .name("emails")
  .description("Manage campaign email bindings and follow-up sequences")
  .addCommand(listEmailsCommand)
  .addCommand(upsertEmailsCommand)
  .addCommand(updateEmailCommand);
