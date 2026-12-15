import { computed, type Computed } from "ccstate";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";

export const COMPUTER_USE_INSTRUCTION =
  "Mac GUI: okou remote guide and computer-use. Respect requested device.";

export function createComputerUsePrompt(
  event$: Computed<Promise<PickedThreadInputEvent | null>>,
): Computed<Promise<RunPrompt>> {
  return computed(async (get): Promise<RunPrompt> => {
    const event = await get(event$);
    const automation =
      event?.contextType === "automation" || event?.contextType === "proactive";
    const computerUseContext =
      event && !automation ? COMPUTER_USE_INSTRUCTION : "";
    return {
      systemPromptVariables: { computerUseContext },
      userPromptVariables: {},
    };
  });
}
