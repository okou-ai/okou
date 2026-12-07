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
    if (isFeatureEnabled(FeatureSwitchKey.RemoteDevices, features)) {
      const computerUseContext =
        event && !automation
          ? [
              "# Computer Use",
              "Find the Desktop connection with `okou remote list --json`. After confirming device access, pass its connection ID as `--connection-id` to `okou computer-use shell` commands (see `okou computer-use shell --help` for session behavior).",
              "For macOS desktop GUI automation, run `agent-desktop` (bundled in Okou Desktop and on PATH in Desktop Shell) through `okou computer-use shell cmd` and follow the `computer-use` skill. When a screenshot is needed in the sandbox, capture it to `/tmp` on the Mac and pull it with `okou pipe` and `rsync`.",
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
              "Interactive Mac Shell: use `okou computer-use shell --help`. Shell commands use this same authorized computer; no host or SSH connection is needed.",
              "Every Shell operation requires temporary user approval for this Web Chat and computer. If access is required, run `okou computer-use shell request-access --reason '<why this task needs Shell>'`. When this is the turn's only access action, add `--callback-prompt '<brief task and next step>'` to continue automatically after approval. Omit the callback when other access actions are also needed. Share the link and end the current Run. The user can approve after this Run ends. Recheck access there. Do not wait for approval or replay uncertain input. Approval lasts one hour; expiry/revocation blocks subsequent operations without closing existing PTYs.",
              "Use `shell cmd '<command>'` to run, `shell cmd --session <id> --input '<exact text>'` or `--key Enter` / `--key Ctrl+C` to interact, and `shell cmd --session <id> --cursor <nextCursor>` with no command to observe without replaying input. A result with commandState=running is not command completion; use the returned state and exitCode.",
              "Shell sessions belong to this computer/account/workspace across runs, start at Mac home unless --cwd is used for creation, and retain cd/environment. `shell list` lists its live sessions; multiple sessions require --session. Sessions and their background jobs stay open until `shell close`, shell exit, Desktop Stop or logout; close sessions you no longer need. Never resend uncertain input after an operation timeout or reconnect.",
              ...(automation
                ? []
                : [
                    "For macOS desktop GUI automation, run `agent-desktop` (bundled in Okou Desktop and on PATH in Desktop Shell) through `okou computer-use shell cmd` and follow the `computer-use` skill.",
                    "The computer may go offline while this run is active. If a command reports that the computer is unavailable or offline, ask the user to reconnect Okou Computer Use on that computer, then retry.",
                  ]),
            ].join(automation ? "\n\n" : "\n")
          : "",
      },
      userPromptVariables: {},
    };
  });
}
