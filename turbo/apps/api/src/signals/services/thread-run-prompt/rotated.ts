import { computed, type Computed } from "ccstate";
import type { IncompleteContext } from "./incomplete";
import type { RunPrompt } from "../run-prompt-and-skills";

/** Preserve incomplete-round recovery independently of native continuation. */
export function createRotatedPrompt(
  incompleteContext$: Computed<Promise<IncompleteContext | null>>,
): Computed<
  Promise<{ prompt: RunPrompt; userRequests: readonly string[] } | null>
> {
  return computed(async (get) => {
    const context = await get(incompleteContext$);
    if (!context) {
      return null;
    }
    return {
      prompt: {
        systemPromptVariables: {},
        userPromptVariables: { continuationContext: context.text },
      },
      userRequests: context.userRequests,
    };
  });
}
