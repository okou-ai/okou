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
            "Find the Desktop connection with `okou remote list --json` and confirm its `accessAllowed` is `true` before running `okou remote` operations on it; `okou remote exec` also accepts `--cwd`, `--wait` and `--out`.",
            "For macOS desktop GUI automation, run `agent-desktop` (bundled in Okou Desktop and on PATH) via `okou remote exec` and follow the `computer-use` skill. When a screenshot is needed in the sandbox, capture it to `/tmp` on the Mac and pull it with `okou remote download`.",
          ].join("\n")
        : "";
    return {
      systemPromptVariables: { computerUseContext },
      userPromptVariables: {},
    };
  });
}
