import { computed, type Computed } from "ccstate";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";

export function createComputerUsePrompt(
  event$: Computed<Promise<PickedThreadInputEvent | null>>,
): Computed<Promise<RunPrompt>> {
  return computed(async (get): Promise<RunPrompt> => {
    const event = await get(event$);
    const automation =
      event?.contextType === "automation" || event?.contextType === "proactive";
    const computerUseContext =
      event && !automation
        ? [
            "# Computer Use",
            "Find the Desktop connection with `okou remote list --json` and check its services when present (otherwise confirm `accessAllowed` is `true`). Use exec for commands and rsync transfers, forward for pipe. Respect deny. On batchAccess Macs omit --service for a batch or select a single non-denied service. For ask, run `okou remote request-access` once without --service on unifiedAccess Macs. Add `--service <service>` for per-service devices. `okou remote exec` also accepts `--cwd`, `--wait` and `--out`.",
            "For macOS desktop GUI automation, run `agent-desktop` (bundled in Okou Desktop and on PATH) via `okou remote exec` and follow the `computer-use` skill. When a screenshot is needed in the sandbox, capture it to `/tmp` on the Mac and pull it with `okou remote download`.",
          ].join("\n")
        : "";
    return {
      systemPromptVariables: { computerUseContext },
      userPromptVariables: {},
    };
  });
}
