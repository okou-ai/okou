import type {
  DraftReplacement,
  DraftReplacementReceipt,
  SuggestionPreset,
} from "@okouai/api-contracts/validators/chat-threads";
import type { ChatThreadFollowup } from "@okouai/api-contracts/contracts/chat-thread-followup";
import type {
  ChatThreadWorkspace,
  PersistedAttachment,
  UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";

export type ChatThreadWorkspaceColumn = ChatThreadWorkspace;
export type ChatThreadDraftAttachments = PersistedAttachment[];
export interface ChatThreadDraftReplacement {
  current: DraftReplacementReceipt;
  history: (DraftReplacement & { expiresAt: number })[];
}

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
