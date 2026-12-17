import {
  createCampaignInputSchema,
  listCampaignsQuerySchema,
  mergeCampaignInputSchema,
  updateCampaignInputSchema,
} from "@okouai/api-contracts/contracts/campaign";
import { Command } from "commander";

import {
  createCampaign,
  getCampaign,
  linkCampaignThread,
  listCampaignSenderConnectors,
  listCampaigns,
  mergeCampaign,
  updateCampaign,
} from "../../lib/api/domains/campaign";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { campaignContactsCommand } from "./contacts";
import { campaignEmailsCommand } from "./emails";
import { campaignFormCommand } from "./form";
import {
  readJsonInput,
  resolveOptionalThreadId,
  resolveThreadId,
} from "./shared";
import { campaignStrategyCommand } from "./strategy";

const listCampaignsCommand = new Command()
  .name("list")
  .description("List owned campaigns or campaigns linked to a chat thread")
  .option("--thread-id <uuid>", "Filter by chat thread UUID")
  .option(
    "--status <status>",
    "Filter by status: sourcing | draft | running | paused | completed",
  )
  .option("--limit <number>", "Maximum campaigns to return (1-100)")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(
      async (opts: {
        readonly threadId?: string;
        readonly status?: string;
        readonly limit?: string;
        readonly json?: boolean;
      }) => {
        const query = listCampaignsQuerySchema.parse({
          ...(opts.threadId ? { threadId: opts.threadId } : {}),
          ...(opts.status ? { status: opts.status } : {}),
          ...(opts.limit ? { limit: opts.limit } : {}),
        });
        const result = await listCampaigns(query);
        if (opts.json || result.campaigns.length === 0) {
          console.log(JSON.stringify(result, null, 2));
          return;
        }
        for (const item of result.campaigns) {
          console.log(
            `${item.id}  [${item.status}]  ${item.title} (${item.counts.totalContacts} contacts)  ${item.campaignUrl}`,
          );
        }
      },
    ),
  );

const createCampaignCommand = new Command()
  .name("create")
  .description(
    "Create a campaign (defaults to sourcing status) and link it to the current chat thread",
  )
  .option("--title <title>", "Campaign title (when not using --stdin/--file)")
  .option("--thread-id <uuid>", "Override OKOU_CHAT_THREAD_ID")
  .option("--status <status>", "Initial status: sourcing | draft")
  .option("--file <path>", "Read JSON campaign payload from file")
  .option("--stdin", "Read JSON campaign payload from stdin")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(
      async (opts: {
        readonly title?: string;
        readonly threadId?: string;
        readonly status?: string;
        readonly file?: string;
        readonly stdin?: boolean;
        readonly json?: boolean;
      }) => {
        const raw =
          opts.file || opts.stdin || !opts.title
            ? await readJsonInput(opts)
            : {};
        const base =
          typeof raw === "object" && raw !== null
            ? (raw as Record<string, unknown>)
            : {};
        const threadId = resolveOptionalThreadId(
          opts.threadId ??
            (typeof base.threadId === "string" ? base.threadId : undefined),
        );
        const payload = createCampaignInputSchema.parse({
          ...base,
          ...(opts.title ? { title: opts.title } : {}),
          ...(opts.status ? { status: opts.status } : {}),
          ...(threadId ? { threadId } : {}),
        });
        const result = await createCampaign(payload);
        if (opts.json) {
          console.log(JSON.stringify(result, null, 2));
          return;
        }
        console.log(
          `Created campaign (${result.campaignId}, status=${result.campaign.status}).\n\n${result.campaignUrl}`,
        );
      },
    ),
  );

const getCampaignCommand = new Command()
  .name("get")
  .description("Read campaign details, contacts, email strategy, and emails")
  .argument("<campaignId>", "Campaign UUID")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(
      async (campaignId: string, opts: { readonly json?: boolean }) => {
        const result = await getCampaign(campaignId);
        console.log(
          JSON.stringify(opts.json ? result : result.campaign, null, 2),
        );
      },
    ),
  );

const updateCampaignCommand = new Command()
  .name("update")
  .description("Update campaign title, status, persona, or email strategy")
  .argument("<campaignId>", "Campaign UUID")
  .option("--file <path>", "Read JSON patch from file")
  .option("--stdin", "Read JSON patch from stdin")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(
      async (
        campaignId: string,
        opts: {
          readonly file?: string;
          readonly stdin?: boolean;
          readonly json?: boolean;
        },
      ) => {
        const raw = await readJsonInput(opts);
        const payload = updateCampaignInputSchema.parse(raw);
        const result = await updateCampaign(campaignId, payload);
        if (opts.json) {
          console.log(JSON.stringify(result, null, 2));
          return;
        }
        console.log(
          `Updated campaign (${result.campaign.title}, status=${result.campaign.status}).\n\n${result.campaignUrl}`,
        );
      },
    ),
  );

const linkThreadCommand = new Command()
  .name("link-thread")
  .description("Link an existing campaign to a chat thread (N:M)")
  .argument("<campaignId>", "Campaign UUID")
  .option("--thread-id <uuid>", "Override OKOU_CHAT_THREAD_ID")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(
      async (
        campaignId: string,
        opts: { readonly threadId?: string; readonly json?: boolean },
      ) => {
        const threadId = resolveThreadId(opts.threadId);
        const result = await linkCampaignThread(campaignId, threadId);
        if (opts.json) {
          console.log(JSON.stringify(result, null, 2));
          return;
        }
        console.log(`Linked campaign ${campaignId} to thread ${threadId}.`);
      },
    ),
  );

const mergeCampaignCommand = new Command()
  .name("merge")
  .description(
    "Merge contacts and thread links from a sourcing/source campaign into an existing target campaign",
  )
  .argument("<sourceCampaignId>", "Source campaign UUID")
  .requiredOption("--into <targetCampaignId>", "Target campaign UUID")
  .option("--keep-source", "Do not delete the source campaign after merging")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(
      async (
        sourceCampaignId: string,
        opts: {
          readonly into: string;
          readonly keepSource?: boolean;
          readonly json?: boolean;
        },
      ) => {
        const payload = mergeCampaignInputSchema.parse({
          targetCampaignId: opts.into,
          ...(opts.keepSource ? { deleteSource: false } : {}),
        });
        const result = await mergeCampaign(sourceCampaignId, payload);
        if (opts.json) {
          console.log(JSON.stringify(result, null, 2));
          return;
        }
        console.log(
          `Merged ${result.mergedCount} contacts into campaign ${result.targetCampaignId} (${result.skippedDuplicateCount} duplicates skipped).\n\n${result.targetCampaignUrl}`,
        );
      },
    ),
  );

const sendersCommand = new Command()
  .name("senders")
  .description("List connected Gmail/Outlook sender accounts for campaigns")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(async () => {
      const result = await listCampaignSenderConnectors();
      console.log(JSON.stringify(result, null, 2));
    }),
  );

export const campaignCommand = new Command()
  .name("campaign")
  .description(
    "Manage people-search criteria forms, outreach campaigns, contacts, email strategies, and sequences",
  )
  .addHelpText(
    "after",
    `
Workflow:
  1. Optional criteria clarification: \`okou campaign form create --stdin\` -> return formUrl on its own line.
  2. Create or reuse a campaign: \`okou campaign list --json\` or \`okou campaign create --stdin\`.
  3. Add sourced contacts: \`okou campaign contacts add <campaignId> --stdin\`.
  4. Configure email strategy: \`okou campaign strategy create --stdin\` (auto-picks default Gmail/Outlook sender).
  5. Bind step-0 mail drafts & pre-generate follow-ups: \`okou campaign emails upsert <campaignId> --stdin\`.`,
  )
  .addCommand(campaignFormCommand)
  .addCommand(listCampaignsCommand)
  .addCommand(createCampaignCommand)
  .addCommand(getCampaignCommand)
  .addCommand(updateCampaignCommand)
  .addCommand(linkThreadCommand)
  .addCommand(mergeCampaignCommand)
  .addCommand(sendersCommand)
  .addCommand(campaignContactsCommand)
  .addCommand(campaignStrategyCommand)
  .addCommand(campaignEmailsCommand);
