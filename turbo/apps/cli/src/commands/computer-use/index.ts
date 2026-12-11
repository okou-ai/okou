import { Command } from "commander";
import { createShellCommand } from "./shell";

const computerUseHelpText = `
Workflow:
  1. Start the Okou Desktop app and make sure the computer is online.
     Use "okou remote list --json" to find the Desktop connection ID and
     confirm accessAllowed is true (or request access with
     "okou remote request-access <device-id> --reason <purpose>").
  2. Run macOS GUI automation with "agent-desktop" (bundled in Okou Desktop and
     on PATH) through "okou remote exec --connection-id <id> --reason <purpose>".
     Use "okou computer-use shell" only when a persistent interactive PTY is needed.
  3. When you need a screenshot in the sandbox, save it to /tmp on the Mac with
     "agent-desktop screenshot" and pull it with
     "okou remote download --connection-id <id> --reason <purpose> /tmp/<file> <local-path>".

Examples:
  Check agent-desktop permissions on the connected Mac:
    okou remote exec --connection-id <id> --reason "Check agent-desktop status" 'agent-desktop status'

  Take a skeleton snapshot of Google Chrome:
    okou remote exec --connection-id <id> --reason "Snapshot Chrome" 'agent-desktop snapshot --app "Google Chrome" --skeleton -i --compact'

  Find a button by role and label:
    okou remote exec --connection-id <id> --reason "Find Approve button" 'agent-desktop find --app "Google Chrome" --role button --name "Approve"'`;

export const computerUseCommand = new Command("computer-use")
  .description("Desktop shell and macOS Computer Use through Okou CLI")
  .addCommand(createShellCommand())
  .addHelpText("after", computerUseHelpText);
