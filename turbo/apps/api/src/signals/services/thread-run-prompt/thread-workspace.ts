import { computed, type Computed } from "ccstate";
import type { ThreadWorkspaceFacts } from "../chat-run-preparation-facts";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";

function renderThreadWorkspaceContext(workspace: ThreadWorkspaceFacts): string {
  const lines = [
    "# Thread workspace",
    "",
    "The user attached this chat to a folder on one of their computers, to say where this chat's work lives.",
    "",
    `- Computer: ${workspace.computerName} (Desktop connection ${workspace.connectionId}, device ${workspace.deviceId})`,
    `- Folder: ${workspace.path}`,
    "",
    "How the two machines relate:",
    "- This run executes in a cloud sandbox with its own file system. The folder is not copied into it, and nothing syncs in either direction on its own.",
    "- The computer accepts no inbound connections. Desktop dials out, so every channel is opened from the sandbox through Okou.",
    `- \`okou computer-use shell cmd --connection-id ${workspace.connectionId} --new --cwd <folder>\` runs commands on the computer as the user, starting in the folder. The shell reaches whatever that user account can; the folder marks the user's intent, not a sandbox boundary.`,
    `- \`okou pipe forward <port> --connection-id ${workspace.connectionId}\` makes a loopback port on the computer reachable at 127.0.0.1:<port> in the sandbox. It is a plain TCP tunnel: whatever serves that port (an rsync daemon, \`git daemon\`, a dev server) is started on the computer first, for example through Desktop Shell. macOS ships openrsync, which supports \`--daemon\`.`,
    "- Throughput is bounded by the computer's upload link and any proxy on it, and can be far below the sandbox's own bandwidth.",
    "- When the folder is a git repository with a remote the sandbox can reach, that remote is a second path: it carries history and does not depend on the computer staying online.",
    "- Writes into the folder change the user's working copy immediately. Files deleted or overwritten through the shell skip the Trash.",
  ];
  return lines.join("\n");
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
