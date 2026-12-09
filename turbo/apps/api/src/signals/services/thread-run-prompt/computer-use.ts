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
    const automation =
      event?.contextType === "automation" || event?.contextType === "proactive";
    if (!isFeatureEnabled(FeatureSwitchKey.RemoteDevices, features)) {
      return {
        systemPromptVariables: { computerUseContext: "" },
        userPromptVariables: {},
      };
    }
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
  });
}
