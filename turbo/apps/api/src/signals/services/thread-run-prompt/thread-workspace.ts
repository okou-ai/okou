import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { computed, type Computed } from "ccstate";
import { nowDate } from "../../../lib/time";
import type { ThreadWorkspaceFacts } from "../chat-run-preparation-facts";
import type { RunPrompt } from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";

const HOST_ONLINE_WINDOW_MS = 90 * 1000;

function formatAccessState(workspace: ThreadWorkspaceFacts, at: Date): string {
  const allowed =
    workspace.accessAllowed &&
    (workspace.accessExpiresAt === null ||
      workspace.accessExpiresAt.getTime() > at.getTime());
  if (allowed) {
    if (workspace.accessExpiresAt !== null) {
      return `- Device access: allowed until ${workspace.accessExpiresAt.toISOString()}. After that, commands to this computer return 404 until the user approves again; \`okou remote request-access ${workspace.deviceId} --reason <why>\` produces the approval link. An approval lasts one hour and covers all of the user's chats.`;
    }
    return `- Device access: allowed.`;
  }
  const expiredNote =
    workspace.accessExpiresAt !== null
      ? ` (the last approval expired at ${workspace.accessExpiresAt.toISOString()})`
      : "";
  return `- Device access: not allowed right now${expiredNote}. Commands to this computer return 404 until the user approves; \`okou remote request-access ${workspace.deviceId} --reason <why>\` produces the approval link. An approval lasts one hour and covers all of the user's chats.`;
}

function formatDesktopState(workspace: ThreadWorkspaceFacts, at: Date): string {
  const online =
    workspace.status === "online" &&
    at.getTime() - workspace.lastSeenAt.getTime() <= HOST_ONLINE_WINDOW_MS;
  if (online) {
    return `- Desktop: online, last seen ${workspace.lastSeenAt.toISOString()}.`;
  }
  return `- Desktop: offline, last seen ${workspace.lastSeenAt.toISOString()}. Commands to this computer fail until Desktop reconnects; this run has not seen the folder's current contents.`;
}

function renderThreadWorkspaceContext(args: {
  readonly workspace: ThreadWorkspaceFacts;
  readonly shellEnabled: boolean;
  readonly startedAt: Date;
}): string {
  const { workspace, shellEnabled, startedAt } = args;
  const online =
    workspace.status === "online" &&
    startedAt.getTime() - workspace.lastSeenAt.getTime() <=
      HOST_ONLINE_WINDOW_MS;
  const lines = [
    "# Thread workspace",
    "",
    "The user attached this chat to a folder on one of their computers, to say where this chat's work lives.",
    "",
    `- Computer: ${workspace.computerName} (Desktop connection ${workspace.connectionId}, device ${workspace.deviceId})`,
    `- Folder: ${workspace.path}`,
    "",
    `State when this run started (${startedAt.toISOString()}):`,
    formatDesktopState(workspace, startedAt),
    formatAccessState(workspace, startedAt),
    ...(online && shellEnabled ? ["- Desktop Shell: available."] : []),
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
  features$: Computed<Promise<FeatureSwitchContext>>,
): Computed<Promise<RunPrompt>> {
  return computed(async (get): Promise<RunPrompt> => {
    const [event, features] = await Promise.all([get(event$), get(features$)]);
    const automation =
      event?.contextType === "automation" || event?.contextType === "proactive";
    const workspace = event?.preparation.threadWorkspace;
    if (!workspace || automation) {
      return {
        systemPromptVariables: { threadWorkspaceContext: "" },
        userPromptVariables: {},
      };
    }
    const shellEnabled = isFeatureEnabled(
      FeatureSwitchKey.DesktopShell,
      features,
    );
    return {
      systemPromptVariables: {
        threadWorkspaceContext: renderThreadWorkspaceContext({
          workspace,
          shellEnabled,
          startedAt: nowDate(),
        }),
      },
      userPromptVariables: {},
    };
  });
}
