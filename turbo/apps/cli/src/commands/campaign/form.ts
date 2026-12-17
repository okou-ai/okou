import { createPeopleFormInputSchema } from "@okouai/api-contracts/contracts/campaign";
import { Command } from "commander";

import {
  createPeopleForm,
  getPeopleForm,
} from "../../lib/api/domains/campaign";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { readJsonInput, resolveThreadId } from "./shared";

interface FormCreateOptions {
  readonly threadId?: string;
  readonly file?: string;
  readonly stdin?: boolean;
  readonly json?: boolean;
}

interface FormGetOptions {
  readonly json?: boolean;
}

const createFormCommand = new Command()
  .name("create")
  .description(
    "Create a criteria clarification form card for the current chat thread",
  )
  .option("--thread-id <uuid>", "Override OKOU_CHAT_THREAD_ID")
  .option("--file <path>", "Read JSON form definition from file")
  .option("--stdin", "Read JSON form definition from stdin")
  .option("--json", "Output full response as JSON")
  .addHelpText(
    "after",
    `
Example:
  okou campaign form create --stdin <<'EOF'
  {
    "title": "Confirm your search criteria",
    "confirmLabel": "Find matches",
    "fields": [
      {
        "key": "roles",
        "label": "Target roles",
        "type": "multi_select",
        "required": true,
        "options": [
          { "value": "cto", "label": "CTO" },
          { "value": "vp_eng", "label": "VP Engineering" }
        ],
        "defaultValue": ["cto"]
      },
      {
        "key": "count",
        "label": "Number of contacts",
        "type": "number",
        "defaultValue": 10
      }
    ]
  }
  EOF`,
  )
  .action(
    withErrorHandler(async (opts: FormCreateOptions) => {
      const raw = await readJsonInput(opts);
      const threadId = resolveThreadId(opts.threadId);
      const payload = createPeopleFormInputSchema.parse({
        ...(typeof raw === "object" && raw !== null ? raw : {}),
        threadId,
      });
      const result = await createPeopleForm(payload);
      if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
        return;
      }
      console.log(
        `Return the exact form URL on its own line, separated from other text by blank lines, and end the turn so the user can confirm criteria:\n\n${result.formUrl}`,
      );
    }),
  );

const getFormCommand = new Command()
  .name("get")
  .description("Read a criteria clarification form and any confirmed values")
  .argument("<formId>", "People form UUID")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(async (formId: string, opts: FormGetOptions) => {
      const result = await getPeopleForm(formId);
      console.log(JSON.stringify(opts.json ? result : result.form, null, 2));
    }),
  );

export const campaignFormCommand = new Command()
  .name("form")
  .description("Create and inspect standalone criteria clarification forms")
  .addCommand(createFormCommand)
  .addCommand(getFormCommand);
