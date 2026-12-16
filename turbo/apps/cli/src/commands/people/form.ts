import {
  createPeopleFormInputSchema,
  type CreatePeopleFormInput,
} from "@okouai/api-contracts/contracts/people";
import { Command } from "commander";

import { createPeopleForm, getPeopleForm } from "../../lib/api/domains/people";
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
    "Create a dynamic criteria form card for the current chat thread",
  )
  .option("--thread-id <uuid>", "Override OKOU_CHAT_THREAD_ID")
  .option("--file <path>", "Read JSON form definition from file")
  .option("--stdin", "Read JSON form definition from stdin")
  .option("--json", "Output full response as JSON")
  .addHelpText(
    "after",
    `
Example:
  okou people form create --stdin <<'EOF'
  {
    "skillSlug": "b2b-prospecting",
    "title": "Confirm your target buyer criteria",
    "submitLabel": "Find first 10 matches",
    "fields": [
      {
        "key": "roles",
        "label": "Target roles",
        "type": "multi_select",
        "required": true,
        "options": [
          { "value": "vp_eng", "label": "VP Engineering" },
          { "value": "cto", "label": "CTO" }
        ],
        "defaultValue": ["vp_eng", "cto"]
      }
    ]
  }
  EOF`,
  )
  .action(
    withErrorHandler(async (opts: FormCreateOptions) => {
      const raw = await readJsonInput(opts);
      const threadId = resolveThreadId(opts.threadId);
      const payload: CreatePeopleFormInput = createPeopleFormInputSchema.parse({
        ...(typeof raw === "object" && raw !== null ? raw : {}),
        threadId,
      });
      const result = await createPeopleForm(payload);
      if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
        return;
      }
      console.log(
        `Return the exact form URL on its own line, separated from other text by blank lines, and end the turn so the user can fill in and submit the criteria form.\n\n${result.formUrl}`,
      );
    }),
  );

const getFormCommand = new Command()
  .name("get")
  .description("Read a people criteria form and any submitted user answers")
  .argument("<formId>", "People form UUID")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(async (formId: string, opts: FormGetOptions) => {
      const result = await getPeopleForm(formId);
      if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
        return;
      }
      console.log(JSON.stringify(result.form, null, 2));
    }),
  );

export const formCommand = new Command()
  .name("form")
  .description("Create and inspect dynamic people-search criteria forms")
  .addCommand(createFormCommand)
  .addCommand(getFormCommand);
