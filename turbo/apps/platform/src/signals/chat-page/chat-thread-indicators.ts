import {
  syncVisibleGitFolders$,
  reloadThreadGit$,
  hasGitConsumers$,
} from "../projects/project-git.ts";
import { command, computed, state } from "ccstate";
import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { rootSignal$, rootVersion$ } from "../root-signal.ts";
import { detach, Reason, throttleCommand } from "../utils.ts";
import {
  clearOptimisticReadMark$,
  optimisticReadMarks$,
  recordOptimisticReadMark$,
} from "./optimistic-chat-thread-read-marks.ts";

const CHAT_THREAD_INDICATORS_RELOAD_THROTTLE_MS = 1000;

const chatThreadIndicatorsReload$ = state(0);

/** Async computed — reads chat thread indicators from the API. */
export const chatThreadIndicators$ = computed(async (get) => {
  get(chatThreadIndicatorsReload$);
  const client = get(apiClient$)(chatThreadsContract);
  const result = await accept(client.indicators(), [200]);
  return result.body;
});

const reloadChatThreadIndicators$ = command(({ set }) => {
  set(chatThreadIndicatorsReload$, (value) => {
    return value + 1;
  });
});

const refreshChatThreadIndicators$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const previous = get(hasGitConsumers$)
      ? get(sidebarActiveThreadIds$)
      : undefined;
    set(reloadChatThreadIndicators$);
    const [before, after] = await Promise.all([
      previous,
      get(sidebarActiveThreadIds$),
    ]);
    signal.throwIfAborted();
    set(syncVisibleGitFolders$);
    if (before) {
      const changed = new Set(before);
      for (const id of after) {
        if (!changed.delete(id)) {
          changed.add(id);
        }
      }
      if (changed.size) {
        await set(reloadThreadGit$, changed, signal);
      }
    }
  },
);

const chatThreadIndicatorsRefreshThrottle$ = computed((get) => {
  get(rootVersion$);
  return throttleCommand(
    refreshChatThreadIndicators$,
    CHAT_THREAD_INDICATORS_RELOAD_THROTTLE_MS,
  );
});

/**
 * Indicators change only on the server's explicit signals: Run start, Run
 * terminal markers, mute, hide or delete (`chatIndicatorsChanged`), and read
 * cursors (`chatThreadReadCursorUpdated`). Run output does not refetch them.
 * Both topics share this throttle so bursty run/read transitions coalesce.
 */
export const startChatThreadIndicatorsRefresh$ = command(({ get, set }) => {
  const signal = get(rootSignal$);
  detach(
    set(get(chatThreadIndicatorsRefreshThrottle$), signal),
    Reason.Daemon,
    "chat thread indicators refresh",
  );
});

const refreshIndicatorsAndClearOptimisticReadMark$ = command(
  async (
    { get, set },
    threadId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    const priorMark = get(optimisticReadMarks$).get(threadId);
    await set(get(chatThreadIndicatorsRefreshThrottle$), signal);
    signal.throwIfAborted();
    if (
      priorMark !== undefined &&
      get(optimisticReadMarks$).get(threadId) === priorMark
    ) {
      set(clearOptimisticReadMark$, threadId);
    }
  },
);

export const handleChatThreadReadCursorUpdated$ = command(
  ({ get, set }, payload: unknown) => {
    const signal = get(rootSignal$);
    if (
      typeof payload === "object" &&
      payload !== null &&
      "threadId" in payload &&
      typeof payload.threadId === "string" &&
      "lastReadAt" in payload
    ) {
      if (payload.lastReadAt === null) {
        detach(
          set(
            refreshIndicatorsAndClearOptimisticReadMark$,
            payload.threadId,
            signal,
          ),
          Reason.Daemon,
          "chat thread indicators read-cursor refresh",
        );
        return;
      }
      if (typeof payload.lastReadAt === "string") {
        const parsed = Date.parse(payload.lastReadAt);
        if (!Number.isNaN(parsed)) {
          set(recordOptimisticReadMark$, payload.threadId, parsed);
        }
      }
    }
    set(startChatThreadIndicatorsRefresh$);
  },
);

export const sidebarActiveThreadIds$ = computed(
  async (get): Promise<ReadonlySet<string>> => {
    const indicators = await get(chatThreadIndicators$);
    return new Set(
      Object.entries(indicators.threads).flatMap(([threadId, indicator]) => {
        return indicator === "active" ? [threadId] : [];
      }),
    );
  },
);
