import { Command } from "commander";

import { formCommand } from "./form";
import { listCommand } from "./list";

export const peopleCommand = new Command()
  .name("people")
  .description(
    "Manage dynamic people-search criteria forms and persistent people lists",
  )
  .addHelpText(
    "after",
    `
Workflow:
  1. Create a dynamic criteria form with \`okou people form create --stdin\` and return the formUrl on its own line.
  2. Read submitted answers with \`okou people form get <formId> --json\`.
  3. Create a skill-defined list with \`okou people list create --stdin\` and populate rows via \`okou people list upsert <listId> --stdin\`.
  4. Before refining or drafting outreach, inspect user likes, dislikes, selection, and notes with \`okou people list get <listId> --json\`.`,
  )
  .addCommand(formCommand)
  .addCommand(listCommand);
