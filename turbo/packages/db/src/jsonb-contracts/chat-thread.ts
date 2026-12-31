import type { SuggestionPreset } from "@okouai/api-contracts/validators/chat-threads";
import type { ChatThreadFollowup } from "@okouai/api-contracts/contracts/chat-thread-followup";
import type {
  PersistedAttachment,
  UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";

// Both history and current thread rows use this persisted JSON shape.
export interface ChatThreadWorkspaceColumn {
  readonly connectionId: string;
  readonly path: string;
}
export type ChatThreadDraftAttachments = PersistedAttachment[];

export interface LastThreadRunFollowup {
  // Older API builds can advance last_run_id without clearing this column.
  readonly runId: string;
  readonly result: ChatThreadFollowup | { readonly kind: "none" };
}

// Stored only in a private draft. Message projections skip unknown part kinds,
// including when an older API reads a draft written by a newer browser.
export type ChatThreadDraftUserMessage = {
  version: 1;
  parts: (
    | UserMessageInputDocument["parts"][number]
    | { type: "suggestion_preset"; preset: SuggestionPreset }
  )[];
};
