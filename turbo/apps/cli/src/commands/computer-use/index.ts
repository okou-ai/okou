import { Command } from "commander";
import { readRemoteDevicesEnabled } from "./device-access";
import { createShellCommand } from "./shell";

function computerUseHelpText(remoteDevicesEnabled?: boolean): string {
  const deviceDiscovery =
    remoteDevicesEnabled === false
      ? `  1. Start the Okou Desktop app, make sure the computer is online, and ensure
     Desktop Shell access is approved (run "okou computer-use shell request-access").`
      : `  1. Start the Okou Desktop app and make sure the computer is online.
     Use "okou remote list --json" to find the Desktop connection ID and pass
     it as --connection-id to Shell commands.`;

  return `
Workflow:
${deviceDiscovery}
  2. Run macOS GUI automation with "agent-desktop" (bundled in Okou Desktop and
     on PATH in Desktop Shell) through "okou computer-use shell cmd".
  3. When you need a screenshot in the sandbox, save it to /tmp on the Mac with
     "agent-desktop screenshot", start a loopback rsync daemon on the Mac, and
     pull it over "okou pipe forward <port> --connection-id <id>".

Examples:
  Check agent-desktop permissions on the connected Mac:
    okou computer-use shell cmd 'agent-desktop status' --connection-id <id>

  Take a skeleton snapshot of Google Chrome:
    okou computer-use shell cmd 'agent-desktop snapshot --app "Google Chrome" --skeleton -i --compact' --connection-id <id>

  Find a button by role and label:
    okou computer-use shell cmd 'agent-desktop find --app "Google Chrome" --role button --name "Approve"' --connection-id <id>`;
}

function createComputerUseCommand(
  remoteDevicesEnabled?: boolean,
  forHelp = false,
): Command {
  return new Command("computer-use")
    .description("Desktop shell and macOS Computer Use through Okou CLI")
    .addCommand(createShellCommand(remoteDevicesEnabled, forHelp))
    .addHelpText("after", computerUseHelpText(remoteDevicesEnabled));
}

export const computerUseCommand = createComputerUseCommand();

export async function computerUseCommandForHelp(): Promise<Command> {
  return createComputerUseCommand(await readRemoteDevicesEnabled(), true);
}
