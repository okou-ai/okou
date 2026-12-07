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
    `- \`okou pipe forward <port> --connection-id ${workspace.connectionId}\` forwards a loopback port on the computer to 127.0.0.1:<port> in the sandbox. It is a plain TCP tunnel: start the server on the computer first (e.g. an rsync daemon or dev server via Desktop Shell) and wait for 127.0.0.1:<port> to listen before connecting.`,
    "- File sync with rsync: macOS openrsync supports `rsync --daemon --no-detach --address=127.0.0.1 --port=<port> --config=<file>` with `use chroot = no` and `read only = yes|no`. Detach the daemon from the Shell process group (e.g. `perl -MPOSIX -e 'POSIX::setsid(); exec @ARGV'`), sync with `rsync -a` against `rsync://127.0.0.1:<port>/<module>/`, and stop the daemon when done (unauthenticated loopback; stopping `okou pipe forward` does not stop the daemon).",
    "- Throughput is bounded by the computer's upload link and any proxy on it. For git repos with a reachable remote, cloning from the remote avoids the computer's uplink and leaves rsync for uncommitted changes.",
    "- Writes into the folder change the user's working copy immediately: rsync does not detect conflicts (exclude machine-local dependencies, build outputs, and secrets like `node_modules` or `.env*`), and shell deletes/overwrites skip the Trash.",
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
