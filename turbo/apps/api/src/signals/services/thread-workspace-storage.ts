import type { ChatThreadWorkspaceColumn } from "@okouai/db/jsonb-contracts/chat-thread";
import type { ChatThreadWorkspace } from "@okouai/api-contracts/contracts/chat-threads";
import { chatThreadWorkspaceSchema } from "@okouai/api-contracts/validators/chat-threads";

// Keep existing JSONB rows, constraints and event replay receipts compatible.
export function storeWorkspace(
  workspace: ChatThreadWorkspace | null | undefined,
): ChatThreadWorkspaceColumn | null {
  return workspace
    ? { connectionId: workspace.deviceId, path: workspace.path }
    : null;
}

export function readWorkspace(
  workspace: ChatThreadWorkspaceColumn | null,
): ChatThreadWorkspace | null {
  return (
    workspace &&
    chatThreadWorkspaceSchema.parse({
      deviceId: workspace.connectionId,
      path: workspace.path,
    })
  );
}
