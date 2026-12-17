import {
  addCampaignContactsInputSchema,
  updateCampaignContactInputSchema,
} from "@okouai/api-contracts/contracts/campaign";
import { Command } from "commander";

import {
  addCampaignContacts,
  deleteCampaignContact,
  updateCampaignContact,
} from "../../lib/api/domains/campaign";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { readJsonInput } from "./shared";

interface JsonInputOptions {
  readonly file?: string;
  readonly stdin?: boolean;
  readonly json?: boolean;
}

const addContactsCommand = new Command()
  .name("add")
  .description(
    "Add sourced contacts to a campaign with case-insensitive email deduplication",
  )
  .argument("<campaignId>", "Campaign UUID")
  .option("--file <path>", "Read JSON contacts payload from file")
  .option("--stdin", "Read JSON contacts payload from stdin")
  .option("--json", "Output full response as JSON")
  .addHelpText(
    "after",
    `
Example:
  okou campaign contacts add <campaignId> --stdin <<'EOF'
  {
    "contacts": [
      {
        "name": "Alex Rivera",
        "email": "alex@acme.io",
        "profile": [
          { "key": "role", "label": "Role", "value": "VP Engineering" },
          { "key": "company", "label": "Company", "value": "Acme" }
        ]
      }
    ]
  }
  EOF`,
  )
  .action(
    withErrorHandler(async (campaignId: string, opts: JsonInputOptions) => {
      const raw = await readJsonInput(opts);
      const normalized = Array.isArray(raw) ? { contacts: raw } : raw;
      const payload = addCampaignContactsInputSchema.parse(normalized);
      const result = await addCampaignContacts(campaignId, payload);
      if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
        return;
      }
      console.log(
        `Saved contacts to campaign ${result.campaignId}: +${result.addedCount} added, ${result.updatedCount} updated, ${result.skippedDuplicateCount} duplicate emails skipped (${result.contacts.length} total).`,
      );
    }),
  );

const updateContactCommand = new Command()
  .name("update")
  .description("Update a campaign contact's name, email, status, or profile")
  .argument("<campaignId>", "Campaign UUID")
  .argument("<contactId>", "Contact UUID")
  .option("--file <path>", "Read JSON patch from file")
  .option("--stdin", "Read JSON patch from stdin")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(
      async (campaignId: string, contactId: string, opts: JsonInputOptions) => {
        const raw = await readJsonInput(opts);
        const payload = updateCampaignContactInputSchema.parse(raw);
        const result = await updateCampaignContact(
          campaignId,
          contactId,
          payload,
        );
        console.log(
          JSON.stringify(opts.json ? result : result.contact, null, 2),
        );
      },
    ),
  );

const deleteContactCommand = new Command()
  .name("delete")
  .description("Delete a contact from a campaign")
  .argument("<campaignId>", "Campaign UUID")
  .argument("<contactId>", "Contact UUID")
  .option("--json", "Output confirmation as JSON")
  .action(
    withErrorHandler(
      async (
        campaignId: string,
        contactId: string,
        opts: { readonly json?: boolean },
      ) => {
        await deleteCampaignContact(campaignId, contactId);
        if (opts.json) {
          console.log(JSON.stringify({ deleted: true, contactId }, null, 2));
          return;
        }
        console.log(
          `Deleted contact ${contactId} from campaign ${campaignId}.`,
        );
      },
    ),
  );

export const campaignContactsCommand = new Command()
  .name("contacts")
  .description("Add, update, or remove contacts inside a campaign")
  .addCommand(addContactsCommand)
  .addCommand(updateContactCommand)
  .addCommand(deleteContactCommand);
