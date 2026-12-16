import {
  createPeopleListInputSchema,
  updatePeopleListInputSchema,
  upsertPeopleListRowsInputSchema,
} from "@okouai/api-contracts/contracts/people";
import { Command } from "commander";

import {
  createPeopleList,
  getPeopleList,
  updatePeopleList,
  upsertPeopleListRows,
} from "../../lib/api/domains/people";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { readJsonInput, resolveThreadId } from "./shared";

interface ListCreateOptions {
  readonly threadId?: string;
  readonly file?: string;
  readonly stdin?: boolean;
  readonly json?: boolean;
}

interface ListJsonOptions {
  readonly file?: string;
  readonly stdin?: boolean;
  readonly json?: boolean;
}

interface ListGetOptions {
  readonly json?: boolean;
}

const createListCommand = new Command()
  .name("create")
  .description("Create a persistent dynamic people list for the current thread")
  .option("--thread-id <uuid>", "Override OKOU_CHAT_THREAD_ID")
  .option("--file <path>", "Read JSON list definition from file")
  .option("--stdin", "Read JSON list definition from stdin")
  .option("--json", "Output full response as JSON")
  .addHelpText(
    "after",
    `
Example:
  okou people list create --stdin <<'EOF'
  {
    "skillSlug": "creator-sourcing",
    "title": "AI Coding YouTube Outlier Creators",
    "recommendedAction": "outreach_email",
    "columns": [
      { "key": "channel", "label": "Channel", "type": "link", "visible": true },
      { "key": "outlier_score", "label": "Outlier Score", "type": "number", "sortable": true, "visible": true }
    ]
  }
  EOF`,
  )
  .action(
    withErrorHandler(async (opts: ListCreateOptions) => {
      const raw = await readJsonInput(opts);
      const threadId = resolveThreadId(opts.threadId);
      const payload = createPeopleListInputSchema.parse({
        ...(typeof raw === "object" && raw !== null ? raw : {}),
        threadId,
      });
      const result = await createPeopleList(payload);
      if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
        return;
      }
      console.log(
        `Created people list (${result.listId}). Populate rows with \`okou people list upsert ${result.listId} --stdin\`, then return the exact list URL on its own line:\n\n${result.listUrl}`,
      );
    }),
  );

const getListCommand = new Command()
  .name("get")
  .description(
    "Read a people list including dynamic columns, rows, and user feedback",
  )
  .argument("<listId>", "People list UUID")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(async (listId: string, opts: ListGetOptions) => {
      const result = await getPeopleList(listId);
      if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
        return;
      }
      console.log(JSON.stringify(result.list, null, 2));
    }),
  );

const updateListCommand = new Command()
  .name("update")
  .description("Update title, criteria summary, columns, or recommended action")
  .argument("<listId>", "People list UUID")
  .option("--file <path>", "Read JSON patch from file")
  .option("--stdin", "Read JSON patch from stdin")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(async (listId: string, opts: ListJsonOptions) => {
      const raw = await readJsonInput(opts);
      const payload = updatePeopleListInputSchema.parse(raw);
      const result = await updatePeopleList(listId, payload);
      if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
        return;
      }
      console.log(
        `Updated people list (${result.list.title}).\n\n${result.listUrl}`,
      );
    }),
  );

const upsertListCommand = new Command()
  .name("upsert")
  .description(
    "Upsert rows into a people list by dedupeKey while preserving user feedback, selection, and notes",
  )
  .argument("<listId>", "People list UUID")
  .option("--file <path>", "Read JSON rows payload from file")
  .option("--stdin", "Read JSON rows payload from stdin")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(async (listId: string, opts: ListJsonOptions) => {
      const raw = await readJsonInput(opts);
      const normalized = Array.isArray(raw) ? { rows: raw } : raw;
      const payload = upsertPeopleListRowsInputSchema.parse(normalized);
      const result = await upsertPeopleListRows(listId, payload);
      if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
        return;
      }
      console.log(
        `Saved ${result.list.totalCount} total rows (${result.list.likedCount} liked, ${result.list.selectedCount} selected, ${result.list.verifiedEmailCount} verified emails). Return the exact list URL on its own line:\n\n${result.listUrl}`,
      );
    }),
  );

export const listCommand = new Command()
  .name("list")
  .description("Create, inspect, and update dynamic people lists")
  .addCommand(createListCommand)
  .addCommand(getListCommand)
  .addCommand(updateListCommand)
  .addCommand(upsertListCommand);
