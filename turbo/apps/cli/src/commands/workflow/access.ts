import { invokedAsSkill, workflowTerms } from "../../lib/workflow-terms";
import { Argument, Command } from "commander";
import {
  getWorkflowAccess,
  setWorkflowAccess,
} from "../../lib/api/domains/workflows";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { resolveWorkflowRef } from "./resolve-workflow-ref";

export const accessCommand = new Command("access")
  .description(`Read or change a ${workflowTerms.noun}'s workspace access`)
  .argument(`<${workflowTerms.command}>`, `${workflowTerms.label} ID or name`)
  .addArgument(
    new Argument("[access]", "Omit to read the current access").choices([
      "private",
      "viewer",
      "editor",
    ]),
  )
  .option("--json", "Output the saved access and your permissions as JSON")
  .addHelpText(
    "after",
    `
Examples:
  Read access:              okou ${workflowTerms.command} access weekly-review --json
  Workspace members view:   okou ${workflowTerms.command} access weekly-review viewer
  Workspace members edit:   okou ${workflowTerms.command} access weekly-review editor
  Only you:                 okou ${workflowTerms.command} access weekly-review private

Notes:
  - Only the owner can change access; no workspace admin role is needed
  - Viewers can use and copy the ${workflowTerms.noun}; editors can update its content and files
  - Shared editors cannot delete the ${workflowTerms.noun} or change its access
  - Making it private stops other members' automations that use the ${workflowTerms.noun}`,
  )
  .action(
    withErrorHandler(
      async (
        ref: string,
        requested: "private" | "viewer" | "editor" | undefined,
        options: { readonly json?: boolean },
        command: Command,
      ) => {
        const workflowId = await resolveWorkflowRef(ref);
        const access =
          requested === undefined
            ? await getWorkflowAccess(workflowId)
            : await setWorkflowAccess(workflowId, {
                visibility:
                  requested === "private" ? "private" : "organization",
                organizationRole: requested === "editor" ? "editor" : "viewer",
              });
        if (options.json) {
          // Keep the identifier stable for callers of the old spelling.
          const id = invokedAsSkill(command)
            ? { skillId: workflowId }
            : { workflowId };
          console.log(JSON.stringify({ ...id, ...access }));
          return;
        }
        const label =
          access.visibility === "private"
            ? "Only me"
            : `Workspace · ${access.organizationRole === "editor" ? "Can edit" : "Can view"}`;
        console.log(`${workflowTerms.label} access: ${label}`);
        if (access.canManage) {
          console.log(
            `Change access: okou ${workflowTerms.command} access ${workflowId} <private|viewer|editor>`,
          );
        } else {
          console.log(
            `Only the owner can change access or delete this ${workflowTerms.noun}.`,
          );
        }
      },
    ),
  );
