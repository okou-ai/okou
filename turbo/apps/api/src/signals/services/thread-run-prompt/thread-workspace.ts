import { computed, type Computed } from "ccstate";
import type { ThreadWorkspaceFacts } from "../chat-run-preparation-facts";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";

export function renderThreadWorkspaceContext(
  workspace: ThreadWorkspaceFacts,
): string {
  return `# Thread workspace
${workspace.computerName} (Desktop connection ${workspace.connectionId})
- Folder: ${workspace.path}
Separate cloud filesystem. Remote writes affect real files immediately. Folder is intent, not isolation.`;
}

export function createThreadWorkspacePrompt(
  event$: Computed<Promise<PickedThreadInputEvent | null>>,
): Computed<Promise<RunPrompt>> {
  return computed(async (get): Promise<RunPrompt> => {
    const event = await get(event$);
    const automation =
      event?.contextType === "automation" || event?.contextType === "proactive";
    const workspace = event?.preparation.threadWorkspace;
    if (!workspace || automation) {
      return {
        systemPromptVariables: { threadWorkspaceContext: "" },
        userPromptVariables: {},
      };
    }
    return {
      systemPromptVariables: {
        threadWorkspaceContext: renderThreadWorkspaceContext(workspace),
      },
      userPromptVariables: {},
    };
  });
}
