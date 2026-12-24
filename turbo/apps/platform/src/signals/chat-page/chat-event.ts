import type { ChatRunReference } from "@okouai/api-contracts/contracts/chat-run-reference";
import type { SuggestionContext } from "@okouai/api-contracts/contracts/suggestion-context";
import type { Root } from "hast";
import type { ChatQuestionAnswer } from "./chat-question-answer.ts";
import type { ElicitationActionSignals } from "./elicitation-action-block.ts";
import { command } from "ccstate";
import { toast } from "@okouai/ui/components/ui/sonner";
import { forgetDeletedChat$, navigateToNewChat$ } from "../okou-page/nav.ts";
import {
  pendingDeleteThreadId$,
  setPendingDeleteThreadId$,
} from "../okou-page/sidebar-state.ts";
import { currentChatThreadId$ } from "../chat-thread-list.ts";
import { updatePanelParams$ } from "../route.ts";
import {
  chatThreadArchiveContract,
  chatThreadMuteContract,
  chatThreadByIdContract,
  chatThreadPinContract,
  chatThreadUnpinContract,
  chatThreadRenameContract,
} from "@okouai/api-contracts/client/chat-threads";
import type {
  FeedbackNotePart,
  UserMessageDocument,
  UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { settle, throwIfAbort } from "../utils.ts";
import { ChatDatabaseHttpError } from "../chat-database/http-error.ts";
import { i18n } from "../../i18n/index.ts";
import { firstChatThreadPinOrder } from "@okouai/core/chat-thread-pin-order";
import { sideChatId$ } from "./panel-location.ts";
import {
  chatThreadActionTarget$,
  withPendingChatThreadActions,
} from "./chat-thread-submission.ts";
import {
  canonicalProjectChatThreads$,
  catchUpChatThreadEventSource$,
  chatThreadMetaMap$,
  eventDrivenChatThreads$,
  registerOptimisticChatThreadEvent$,
} from "./chat-thread-event-sourcing.ts";
import type { ChatEvent } from "./chat-event-types.ts";
import type { VoicePlayer } from "./voice-player.ts";
import type { ArtifactSignals } from "./artifact-card-signals.ts";
import type { VisualizationPreferences } from "../okou-page/composer-visualization.ts";

type UserMessagePartOfType<T extends UserMessagePart["type"]> = Extract<
  UserMessagePart,
  { type: T }
>;
type UserMessageSourcePart = UserMessagePartOfType<"source">;
type UserMessageMcpSourcePart = Extract<UserMessageSourcePart, { kind: "mcp" }>;
type UserMessageExternalSourcePart =
  | Exclude<UserMessageSourcePart, UserMessageMcpSourcePart>
  | {
      readonly type: "source";
      readonly kind: "email";
      readonly href?: never;
    };

export type UserMessageRenderPart =
  | ChatQuestionAnswer
  | {
      readonly type: "inline";
      // Feedback notes use the same inline content as the message body.
      readonly part: FeedbackNotePart;
    }
  | {
      readonly type: "source";
      readonly kind: "chat";
      readonly part: ChatRunReference;
    }
  | {
      readonly type: "source";
      readonly kind: "external";
      readonly part: UserMessageExternalSourcePart;
    }
  | {
      readonly type: "source";
      readonly kind: "mcp";
      readonly part: UserMessageMcpSourcePart;
    }
  | {
      readonly type: "automation";
      readonly part: UserMessagePartOfType<"automation">;
    }
  | {
      readonly type: "file";
      readonly part: UserMessagePartOfType<"file">;
      readonly signals: ArtifactSignals;
    }
  | {
      readonly type: "feedback";
      readonly suggestionContext?: SuggestionContext;
      readonly part: UserMessagePartOfType<"feedback">;
    }
  | {
      readonly type: "model";
      readonly part: UserMessagePartOfType<"model">;
    };

export interface UserMessageRenderDocument {
  readonly voicePlayer?: VoicePlayer;
  readonly document: UserMessageDocument;
  readonly parts: readonly UserMessageRenderPart[];
  readonly visualizationPreferences?: VisualizationPreferences;
}

export type EnrichedChatEvent = ChatEvent & {
  /** The parsed body, present once the event entered the render window. */
  tree: Root | undefined;
  isQueued: boolean;
  runModel?: string;
  /** The user's submission time, preserved across delivery replacement events. */
  inputCreatedAt?: string;
  /** The first input of a delivery replacement chain, for a stable identity. */
  inputOriginId?: string;
  userMessageRenderDocument: UserMessageRenderDocument | undefined;
};

/** A group of consecutive events with the same role. */
export interface ChatEventGroup {
  beginEventId: string;
  role: "user" | "assistant";
  events: EnrichedChatEvent[];
  runModel?: string;
  /** Only the current response can ask for input. */
  question?: ElicitationActionSignals;
  /** Only the last eligible assistant group in a run shows its usage chip. */
  showRunUsage?: boolean;
  /** Feedback belongs to the last message action group of a persisted run. */
  responseFeedbackRunId?: string;
}

// ---------------------------------------------------------------------------
// Delete thread
// ---------------------------------------------------------------------------

const confirmChatAbsent$ = command(
  async ({ get, set }, threadId: string, signal: AbortSignal) => {
    const [sync] = await Promise.allSettled([
      set(catchUpChatThreadEventSource$, signal),
    ]);
    signal.throwIfAborted();
    if (sync.status === "rejected") {
      // The list read reports diagnostics only. The dialog has already closed.
      const error: unknown = sync.reason;
      throwIfAbort(error);
      if (!(error instanceof ChatDatabaseHttpError && error.status === 401)) {
        toast.error(
          i18n.t(($) => {
            return $.global.errors.requestFailed;
          }),
        );
      }
      throw error;
    }
    return !get(canonicalProjectChatThreads$).some((thread) => {
      return thread.id === threadId;
    });
  },
);

const requestChatThreadDeletion$ = command(
  async ({ get, set }, threadId: string, signal: AbortSignal) => {
    signal.throwIfAborted();
    const eventId = crypto.randomUUID();
    const client = get(apiClient$)(chatThreadByIdContract);
    const response = await accept(
      client.delete({
        params: { id: threadId },
        query: { eventId },
        fetchOptions: { signal },
      }),
      [204, 404],
      signal,
    );
    signal.throwIfAborted();

    if (response.status === 404) {
      // A protected task can also return NOT_FOUND while remaining visible.
      if (
        response.body.error.code === "NOT_FOUND" &&
        (await set(confirmChatAbsent$, threadId, signal))
      ) {
        return;
      }
      await accept(Promise.resolve(response), [204], signal);
      return;
    }

    // A rejected deletion has no matching event to settle a local edit.
    // Realtime may already have removed the row before the 204 arrived.
    const existingThread = get(eventDrivenChatThreads$).find((thread) => {
      return thread.id === threadId;
    });
    if (existingThread) {
      set(registerOptimisticChatThreadEvent$, {
        id: eventId,
        kind: "deleted",
        chatThreadId: threadId,
      });
    }

    toast.success(
      i18n.t(($) => {
        return $.chat.toasts.deleted;
      }),
    );
  },
);

const deleteChatThread$ = withPendingChatThreadActions(
  requestChatThreadDeletion$,
  (threadId) => {
    return { kind: "delete", threadId };
  },
);

export const confirmPendingDeleteChatThread$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    const threadId = get(pendingDeleteThreadId$);
    if (!threadId) {
      return;
    }
    set(setPendingDeleteThreadId$, null);
    const deleted = await set(deleteChatThread$, threadId, signal);
    signal.throwIfAborted();
    if (!deleted) {
      return;
    }
    set(forgetDeletedChat$, threadId);
    if (get(currentChatThreadId$) === threadId) {
      await set(navigateToNewChat$, signal);
    } else if (get(sideChatId$) === threadId) {
      set(updatePanelParams$, new URLSearchParams());
    }
  },
);

// ---------------------------------------------------------------------------
// Pin / unpin thread
// ---------------------------------------------------------------------------

export const setChatThreadPinned$ = command(
  async (
    { get, set },
    {
      threadId,
      pinned,
      after,
    }: {
      readonly threadId: string;
      readonly pinned: boolean;
      readonly after?: Promise<void> | null;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    if (!set(chatThreadActionTarget$, threadId)) {
      return;
    }
    const threads = get(eventDrivenChatThreads$);
    const eventId = crypto.randomUUID();
    const existingThread = threads.find((thread) => {
      return thread.id === threadId;
    });
    const pinOrder =
      pinned && existingThread
        ? firstChatThreadPinOrder(
            threads.filter((thread) => {
              return thread.id !== threadId;
            }),
          )
        : undefined;
    if (existingThread) {
      set(registerOptimisticChatThreadEvent$, {
        id: eventId,
        pinOrder,
        kind: pinned ? "pinned" : "unpinned",
        chatThreadId: threadId,
      });
    }
    // Render every click immediately, but preserve the order of header saves.
    if (after) {
      // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
      await settle(after, signal);
      // This click is already reflected locally. A pending delete may fail,
      // but a confirmed removal leaves nothing for the queued save to update.
      if (!get(chatThreadMetaMap$).has(threadId)) {
        return;
      }
    }
    signal.throwIfAborted();
    if (pinned) {
      const client = get(apiClient$)(chatThreadPinContract);
      await accept(
        client.pin({
          params: { id: threadId },
          query: { eventId, pinOrder },
          fetchOptions: { signal },
        }),
        [204],
      );
    } else {
      const client = get(apiClient$)(chatThreadUnpinContract);
      await accept(
        client.unpin({
          params: { id: threadId },
          query: { eventId },
          fetchOptions: { signal },
        }),
        [204],
      );
    }
  },
);

export const pinChatThread$ = command(
  ({ set }, threadId: string, signal: AbortSignal) => {
    return set(setChatThreadPinned$, { threadId, pinned: true }, signal);
  },
);

export const unpinChatThread$ = command(
  ({ set }, threadId: string, signal: AbortSignal) => {
    return set(setChatThreadPinned$, { threadId, pinned: false }, signal);
  },
);

// ---------------------------------------------------------------------------
// Archive / unarchive thread
// ---------------------------------------------------------------------------

export const setChatThreadArchived$ = command(
  async (
    { get, set },
    {
      threadId,
      archived,
    }: { readonly threadId: string; readonly archived: boolean },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const eventId = crypto.randomUUID();
    const existingThread = get(eventDrivenChatThreads$).find((thread) => {
      return thread.id === threadId;
    });
    if (existingThread) {
      set(registerOptimisticChatThreadEvent$, {
        id: eventId,
        kind: archived ? "archived" : "unarchived",
        chatThreadId: threadId,
      });
    }
    const client = get(apiClient$)(chatThreadArchiveContract);
    const request = {
      params: { id: threadId },
      query: { eventId },
      fetchOptions: { signal },
    };
    await accept(
      archived ? client.archive(request) : client.unarchive(request),
      [204],
    );
  },
);

// ---------------------------------------------------------------------------
// Mute / unmute thread
// ---------------------------------------------------------------------------

export const setChatThreadMuted$ = command(
  async (
    { get, set },
    { threadId, muted }: { readonly threadId: string; readonly muted: boolean },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const eventId = crypto.randomUUID();
    const thread = get(eventDrivenChatThreads$).find((item) => {
      return item.id === threadId;
    });
    if (thread) {
      set(registerOptimisticChatThreadEvent$, {
        id: eventId,
        kind: "sort_touched",
        chatThreadId: threadId,
        muted,
        createdAt: thread.sortAt,
      });
    }
    const client = get(apiClient$)(chatThreadMuteContract);
    const request = {
      params: { id: threadId },
      query: { eventId },
      fetchOptions: { signal },
    };
    await accept(muted ? client.mute(request) : client.unmute(request), [204]);
    signal.throwIfAborted();
  },
);

// ---------------------------------------------------------------------------
// Rename thread
// ---------------------------------------------------------------------------

export const renameChatThread$ = command(
  async (
    { get, set },
    { threadId, title }: { threadId: string; title: string },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    if (!set(chatThreadActionTarget$, threadId)) {
      return;
    }
    const eventId = crypto.randomUUID();
    set(registerOptimisticChatThreadEvent$, {
      id: eventId,
      kind: "renamed",
      chatThreadId: threadId,
      title,
    });

    const client = get(apiClient$)(chatThreadRenameContract);
    signal.throwIfAborted();
    await accept(
      client.rename({
        params: { id: threadId },
        body: { title, eventId },
        fetchOptions: { signal },
      }),
      [204],
    );
    signal.throwIfAborted();
    // Reconcile the committed title even when its realtime notification is delayed.
    await set(catchUpChatThreadEventSource$, signal);
  },
);
