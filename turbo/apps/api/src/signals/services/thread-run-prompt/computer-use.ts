import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { computed, type Computed } from "ccstate";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";

export function createComputerUsePrompt(
  event$: Computed<Promise<PickedThreadInputEvent | null>>,
  features$: Computed<Promise<FeatureSwitchContext>>,
): Computed<Promise<RunPrompt>> {
  return computed(async (get): Promise<RunPrompt> => {
    const [event, features] = await Promise.all([get(event$), get(features$)]);
    const host = event?.preparation.computerUseHostGrant;
    const automation =
      event?.contextType === "automation" || event?.contextType === "proactive";
    const shellEnabled = isFeatureEnabled(
      FeatureSwitchKey.DesktopShell,
      features,
    );
    if (isFeatureEnabled(FeatureSwitchKey.RemoteDevices, features)) {
      const computerUseContext =
        event && !automation
          ? [
              "# Computer Use",
              "Find the Desktop connection with `okou remote list --json`. After confirming device access, pass its connection ID using the option shown by `okou computer-use list-apps --help`.",
              ...(shellEnabled && event.contextType === "web"
                ? [
                    "Desktop Shell also needs approval for this Web Chat and computer. Check `okou computer-use shell request-access --help` for the connection option. Supply the same Desktop connection ID to the approval request and every Shell command, and give the reason with `--reason <purpose>`. See `okou computer-use shell --help` for approval and session behavior.",
                  ]
                : []),
            ].join("\n")
          : "";
      return {
        systemPromptVariables: { computerUseContext },
        userPromptVariables: {},
      };
    }
    return {
      systemPromptVariables: {
        computerUseContext: host
          ? [
              "# Computer Use",
              `Computer Use is enabled for this run on ${host.displayName}.`,
              ...(shellEnabled
                ? [
                    "Interactive Mac Shell: use `okou computer-use shell --help`. Shell commands use this same authorized computer; no host or SSH connection is needed. The user must enable Shell Access in Desktop Developer Tools.",
                    "Every Shell operation requires temporary user approval for this Web Chat and computer. If access is required, run `okou computer-use shell request-access --reason '<why this task needs Shell>'`. When this is the turn's only access action, add `--callback-prompt '<brief task and next step>'` to continue automatically after approval. Omit the callback when other access actions are also needed. Share the link and end the current Run. The user can approve after this Run ends. Recheck access there. Do not wait for approval or replay uncertain input. Approval lasts one hour; expiry/revocation blocks subsequent operations while existing PTYs retain their normal idle lifetime.",
                    "Use `shell cmd '<command>'` to run, `shell cmd --session <id> --input '<exact text>'` or `--key Enter` / `--key Ctrl+C` to interact, and `shell cmd --session <id> --cursor <nextCursor>` with no command to observe without replaying input. A result with commandState=running is not command completion; use the returned state and exitCode.",
                    "Shell sessions belong to this computer/account/workspace across runs, start at Mac home unless --cwd is used for creation, and retain cd/environment. `shell list` lists its live sessions; multiple sessions require --session. Sessions close after 15 minutes without agent interaction, including unattended jobs. list/status and program output do not renew that timer. Never resend uncertain input after an operation timeout or reconnect.",
                  ]
                : []),
              ...(automation
                ? []
                : [
                    "Use Okou CLI computer-use commands to inspect apps, read app state, and perform desktop actions.",
                    "The computer may go offline while this run is active. If a command reports that the computer is unavailable or offline, ask the user to reconnect Okou Computer Use on that computer, then retry.",
                  ]),
            ].join(automation ? "\n\n" : "\n")
          : "",
      },
      userPromptVariables: {},
    };
  });
}
