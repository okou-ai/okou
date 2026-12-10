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
    `- \`okou remote exec --connection-id ${workspace.connectionId} --cwd "${workspace.path}" --reason "<purpose>" '<command>'\` runs commands on the computer as the user, with the user's real credentials and accounts (use \`--stdin\` for multiline scripts). Fast commands return raw stdout/stderr; long-running or large-output commands detach to live files in \`/tmp/okou-remote/\` (use \`--wait\` / \`--out\` as needed). Use \`okou computer-use shell\` only when an interactive PTY is needed. The command reaches whatever that user account can; the folder marks the user's intent, not a sandbox boundary.`,
    `- \`okou remote download --connection-id ${workspace.connectionId} --reason "<purpose>" <remote-path> <local-path>\` and \`okou remote upload --connection-id ${workspace.connectionId} --reason "<purpose>" <local-path> <remote-path>\` sync files or directories over \`rsync\` without starting a loopback daemon.`,
    `- \`okou remote pipe <port> --connection-id ${workspace.connectionId} --reason "<purpose>"\` forwards a loopback port on the computer to 127.0.0.1:<port> in the sandbox. Start the server on the computer first and wait for 127.0.0.1:<port> to listen before connecting, and stop it when done (stopping \`okou remote pipe\` or ending this run does not stop processes on the computer).`,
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
