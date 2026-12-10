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
    `- \`okou computer-use shell cmd --connection-id ${workspace.connectionId}\` runs commands on the computer as the user, with the user's real credentials and accounts. Reuse an existing idle session in the folder when one is available, or pass \`--new --cwd <folder>\` to start one and close it with \`okou computer-use shell close <id>\` when short-lived work finishes. The shell reaches whatever that user account can; the folder marks the user's intent, not a sandbox boundary.`,
    `- \`okou pipe forward <port> --connection-id ${workspace.connectionId}\` forwards a loopback port on the computer to 127.0.0.1:<port> in the sandbox. Start the server on the computer first and wait for 127.0.0.1:<port> to listen before connecting. Detach servers or long builds from the Shell process group (e.g. \`perl -MPOSIX -e 'POSIX::setsid(); exec @ARGV'\`) so they survive closing the Shell session, and stop them when done (stopping \`okou pipe forward\` or ending this run does not stop processes on the computer).`,
    "- File sync with rsync: macOS openrsync supports `rsync --daemon --no-detach --address=127.0.0.1 --port=<port> --config=<file>` with `use chroot = no` and `read only = yes|no`. Sync with `rsync -a` against `rsync://127.0.0.1:<port>/<module>/` and stop the unauthenticated loopback daemon when done.",
    "- Pulling from the computer or hitting forwarded ports is bounded by the computer's upload link and any local proxy; pushing to the computer uses its download link and is usually much faster. For git repos with a reachable remote, cloning from the remote avoids the computer's uplink and leaves rsync for uncommitted changes. The computer can go offline mid-run (e.g. when it sleeps), and a pipe closes after about a minute disconnected.",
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
