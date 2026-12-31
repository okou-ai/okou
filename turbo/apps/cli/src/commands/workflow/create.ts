import { workflowTerms } from "../../lib/workflow-terms";
import { readWorkflowRecapFile } from "./recap";
import { Command } from "commander";
import chalk from "chalk";
import { readFileSync } from "node:fs";
import { createWorkflow } from "../../lib/api/domains/workflows";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { readSupplementaryFiles } from "../../lib/skill-directory";
import { getOkouChatThreadId } from "../../lib/okou-env";

export const createCommand = new Command()
  .name("create")
  .description(`Create a private or shared workspace ${workflowTerms.noun}`)
  .argument(
    "<name>",
    `${workflowTerms.label} name (lowercase alphanumeric with hyphens)`,
  )
  .option("--instruction <text>", `${workflowTerms.label} instruction text`)
  .option(
    "--instruction-file <path>",
    "Path to a file containing the instruction",
  )
  .option(
    "--dir <path>",
    "Path to a directory of supplementary files (SKILL.md is not allowed)",
  )
  .option(
    "--recap-file <path>",
    "JSON recap with icon, steps, outputs and mermaid (bare flowchart source)",
  )
  .option("--display-name <name>", `${workflowTerms.label} display name`)
  .option("--description <text>", `${workflowTerms.label} description`)
  .option("--public", `Create as an org-public ${workflowTerms.noun}`)
  .addHelpText(
    "after",
    `
Examples:
  okou ${workflowTerms.command} create my-${workflowTerms.command} --instruction "Summarize the inbox"
  okou ${workflowTerms.command} create my-${workflowTerms.command} --instruction-file ./instruction.md
  okou ${workflowTerms.command} create my-${workflowTerms.command} --instruction "Do things" --dir ./${workflowTerms.command}s/my-${workflowTerms.command}/files/
  okou ${workflowTerms.command} create shared-${workflowTerms.command} --instruction "Shared logic" --public

Notes:
  - ${workflowTerms.label} names resolve in the current workspace
  - SKILL.md is synthesized from (name, description, instruction); do not include it
  - --dir uploads supplementary files only; any SKILL.md is rejected
  - This command persists the ${workflowTerms.noun} through the API. Local /home/user/.agents/skills folders are runtime-only and will not sync back
  - New ${workflowTerms.noun}s are private by default
  - Make a private copy: okou ${workflowTerms.command} copy <${workflowTerms.command}-id>`,
  )
  .action(
    withErrorHandler(
      async (
        name: string,
        options: {
          instruction?: string;
          instructionFile?: string;
          recapFile?: string;
          dir?: string;
          displayName?: string;
          description?: string;
          public?: boolean;
        },
      ) => {
        if (options.instruction && options.instructionFile) {
          console.error(
            chalk.red("✗ Use either --instruction or --instruction-file"),
          );
          console.error(chalk.dim("  Provide only one instruction source"));
          process.exit(1);
        }

        const instruction = options.instructionFile
          ? readFileSync(options.instructionFile, "utf-8")
          : options.instruction;

        const files = options.dir
          ? readSupplementaryFiles(options.dir)
          : undefined;

        const workflow = await createWorkflow({
          chatThreadId: getOkouChatThreadId(),
          name,
          instruction,
          files,
          ...readWorkflowRecapFile(options.recapFile),
          displayName: options.displayName,
          description: options.description,
          visibility: options.public ? "public" : undefined,
        });

        console.log(
          chalk.green(`✓ ${workflowTerms.label} "${workflow.name}" created`),
        );
        console.log(`  ID:           ${workflow.id}`);
        console.log(`  Name:         ${workflow.name}`);
        console.log(`  Visibility:   ${workflow.visibility}`);
        if (files) {
          console.log(`  Files:        ${files.length} file(s)`);
        }
        if (workflow.displayName) {
          console.log(`  Display Name: ${workflow.displayName}`);
        }
        if (workflow.description) {
          console.log(`  Description:  ${workflow.description}`);
        }
        console.log();
        console.log(
          `View it: okou ${workflowTerms.command} view ${workflow.id}`,
        );
      },
    ),
  );
