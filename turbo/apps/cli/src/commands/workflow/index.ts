import { WORKFLOW_GUIDE } from "./guide";
import { publishCommand, unpublishCommand } from "./visibility";
import { Command } from "commander";
import { createCommand } from "./create";
import { editCommand } from "./edit";
import { viewCommand } from "./view";
import { listCommand } from "./list";
import { deleteCommand } from "./delete";
import { copyCommand } from "./copy";
import { automationCommand } from "./automation";
import { accessCommand } from "./access";

export const workflowCommand = new Command("workflow")
  .description("Manage workspace skills")
  .addCommand(
    new Command("guide")
      .description("Read skill setup and automation guidance")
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
  Create a skill:          okou workflow create my-workflow --instruction "Do things"
  List skills:             okou workflow list
  View skill content:      okou workflow view <workflow>
  Update skill content:    okou workflow edit <workflow> --instruction "New steps"
  Make a private copy:     okou workflow copy <workflow>
  Read or change access:   okou workflow access <workflow> [private|viewer|editor]
  Manage automations:      okou workflow automation --help
  Delete a skill:          okou workflow delete <workflow> -y

Persistence:
  create and edit persist a durable skill through the API. Supply the skill
  body with --instruction or --instruction-file; SKILL.md is synthesized from
  the name, description, and instruction. --dir uploads supplementary files only
  and rejects a SKILL.md. Editing or creating folders under
  /home/user/.agents/skills changes only this runtime and will not persist or
  sync back.

Automations:
  Use okou workflow automation commands for schedules, monitoring, reminders, and
  event triggers. /loop, CronCreate/CronList/CronDelete, and ScheduleWakeup are
  not available alternatives.`,
  );
