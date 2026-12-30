import { workflowTerms } from "../../lib/workflow-terms";
import { Command } from "commander";
import chalk from "chalk";
import { deleteWorkflow, getWorkflow } from "../../lib/api/domains/workflows";
import { isInteractive, promptConfirm } from "../../lib/utils/prompt-utils";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { resolveWorkflowRef } from "./resolve-workflow-ref";

export const deleteCommand = new Command()
  .name("delete")
  .alias("rm")
  .description(`Delete a ${workflowTerms.noun}`)
  .argument(`<${workflowTerms.command}>`, `${workflowTerms.label} ID or name`)

  .option("-y, --yes", "Skip confirmation prompt")
  .addHelpText(
    "after",
    `
Examples:
  okou ${workflowTerms.command} delete tell-a-joke -y
  okou ${workflowTerms.command} delete <${workflowTerms.command}-id>
  okou ${workflowTerms.command} delete <${workflowTerms.command}-id> -y

Notes:
  - Check okou ${workflowTerms.command} automation list <${workflowTerms.command}> before deletion. To pause one trigger without deleting the procedure use okou ${workflowTerms.command} automation disable <automation>.
  - Verify the target ${workflowTerms.noun} and affected automations after deletion.
  - Use -y to skip confirmation in non-interactive mode`,
  )
  .action(
    withErrorHandler(
      async (workflowRef: string, options: { yes?: boolean }) => {
        const workflowId = await resolveWorkflowRef(workflowRef);
        const workflow = await getWorkflow(workflowId);

        if (!options.yes) {
          if (!isInteractive()) {
            throw new Error("--yes flag is required in non-interactive mode");
          }
          const confirmed = await promptConfirm(
            `Delete ${workflowTerms.noun} '${workflow.name}'?`,
            false,
          );
          if (!confirmed) {
            console.log(chalk.dim("Cancelled"));
            return;
          }
        }

        await deleteWorkflow(workflowId);
        console.log(
          chalk.green(`✓ ${workflowTerms.label} "${workflow.name}" deleted`),
        );
      },
    ),
  );
