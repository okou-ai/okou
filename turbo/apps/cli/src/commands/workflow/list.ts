import { workflowTerms } from "../../lib/workflow-terms";
import { Command } from "commander";
import chalk from "chalk";
import { listWorkflows } from "../../lib/api/domains/workflows";
import { withErrorHandler } from "../../lib/command/with-error-handler";

export const listCommand = new Command()
  .name("list")
  .alias("ls")
  .description(`List workspace ${workflowTerms.noun}s and private overrides`)

  .addHelpText(
    "after",
    `
Examples:
  okou ${workflowTerms.command} list`,
  )
  .action(
    withErrorHandler(async () => {
      const workflows = await listWorkflows();

      if (workflows.length === 0) {
        console.log(chalk.dim(`No ${workflowTerms.noun}s found`));
        console.log(
          chalk.dim(
            `  Create one with: okou ${workflowTerms.command} create <name> --instruction <text>`,
          ),
        );
        return;
      }

      const idWidth = Math.max(
        2,
        ...workflows.map((s) => {
          return s.id.length;
        }),
      );
      const nameWidth = Math.max(
        4,
        ...workflows.map((s) => {
          return s.name.length;
        }),
      );
      const header = [
        "ID".padEnd(idWidth),
        "NAME".padEnd(nameWidth),
        "VISIBILITY".padEnd(10),
        "SLASH RESOLUTION",
        "DESCRIPTION",
      ].join("  ");
      console.log(chalk.dim(header));

      for (const workflow of workflows) {
        const row = [
          workflow.id.padEnd(idWidth),
          workflow.name.padEnd(nameWidth),
          workflow.visibility.padEnd(10),
          workflow.shadowedBy
            ? `Overridden for you by ${workflow.shadowedBy.id}`
            : `/${workflow.name}`,
          workflow.description ?? "-",
        ].join("  ");
        console.log(row);
      }
    }),
  );
