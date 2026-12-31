import { workflowTerms } from "../../lib/workflow-terms";
import { WORKFLOW_GUIDE } from "./guide";
import { publishCommand, unpublishCommand } from "./visibility";
import { Command, Help } from "commander";
import { createCommand } from "./create";
import { editCommand } from "./edit";
import { viewCommand } from "./view";
import { listCommand } from "./list";
import { deleteCommand } from "./delete";
import { copyCommand } from "./copy";
import { automationCommand } from "./automation";
import { accessCommand } from "./access";

// Commander normally advertises the first alias. Keep old input spellings
// executable without teaching them in the Skill or Automation help.
const help = new Help();
const inputAliasHelp = {
  commandUsage(command: Command) {
    return help.commandUsage(command).replace(`|${command.alias()}`, "");
  },
  subcommandTerm(command: Command) {
    const term = help.subcommandTerm(command);
    return command === automationCommand ? term.replace("|trigger", "") : term;
  },
};
automationCommand.configureHelp(inputAliasHelp);

export const workflowCommand = new Command(workflowTerms.command)
  .alias(workflowTerms.command === "skill" ? "workflow" : "skill")
  .configureHelp(inputAliasHelp)
  .description(`Manage workspace ${workflowTerms.noun}s`)
  .addCommand(
    new Command("guide")
      .description(`Read ${workflowTerms.noun} setup and automation guidance`)
      .action(() => {
        console.log(WORKFLOW_GUIDE);
      }),
  )
  .addCommand(createCommand)
  .addCommand(editCommand)
  .addCommand(viewCommand)
  .addCommand(listCommand)
  .addCommand(deleteCommand)
  .addCommand(copyCommand)
  .addCommand(accessCommand)
  .addCommand(publishCommand)
  .addCommand(unpublishCommand)

  .addCommand(automationCommand)
  .addHelpText(
    "after",
    `
Examples:
  Create a ${workflowTerms.noun}:   okou ${workflowTerms.command} create my-${workflowTerms.command} --instruction "Do things"
  List ${workflowTerms.noun}s:          okou ${workflowTerms.command} list
  View ${workflowTerms.noun} content:   okou ${workflowTerms.command} view <${workflowTerms.command}>
  Update ${workflowTerms.noun} content: okou ${workflowTerms.command} edit <${workflowTerms.command}> --instruction "New steps"
  Make a private copy: okou ${workflowTerms.command} copy <${workflowTerms.command}>
  Read or change access:   okou ${workflowTerms.command} access <${workflowTerms.command}> [private|viewer|editor]
  Manage automations:      okou ${workflowTerms.command} automation --help
  Delete a ${workflowTerms.noun}:       okou ${workflowTerms.command} delete <${workflowTerms.command}> -y

Persistence:
  create and edit persist a durable ${workflowTerms.noun} through the API. Supply the ${workflowTerms.noun}
  body with --instruction or --instruction-file; SKILL.md is synthesized from
  the name, description, and instruction. --dir uploads supplementary files only
  and rejects a SKILL.md. Editing or creating folders under
  /home/user/.agents/skills changes only this runtime and will not persist or
  sync back.

Automations:
  Use ${workflowTerms.command} automation commands for schedules, monitoring, reminders, and
  event triggers. /loop, CronCreate/CronList/CronDelete, and ScheduleWakeup are
  not available alternatives.`,
  );
