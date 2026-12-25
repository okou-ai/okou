import { command, computed, state } from "ccstate";
import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";

import type { Indicators } from "@okouai/api-contracts/contracts/chat-threads";
import { createSessionRead } from "../external/account-reads.ts";
import { rootVersion$ } from "../root-signal.ts";
import { detach, Reason, throttleCommand } from "../utils.ts";
import {
  clearOptimisticReadMark$,
  optimisticReadMarks$,
  recordOptimisticReadMark$,
  reconcileReadMarks$,
} from "./optimistic-chat-thread-read-marks.ts";

const CHAT_THREAD_INDICATORS_RELOAD_THROTTLE_MS = 1000;

const chatThreadIndicatorsReload$ = state(0);

export const {
  data$: chatThreadIndicators$,
  setup$: setupChatThreadIndicators$,
} = createSessionRead((client, signal) => {
  return client(chatThreadsContract).indicators({ fetchOptions: { signal } });
}, chatThreadIndicatorsReload$);

const reloadChatThreadIndicators$ = command(({ set }) => {
  set(chatThreadIndicatorsReload$, (value) => {
    return value + 1;
  });
});

function activeIds(threads: Indicators["threads"]) {
  return new Set(
    Object.keys(threads).filter((id) => {
      return threads[id] === "active";
    }),
  );
}

const refreshChatThreadIndicators$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    const marks = get(optimisticReadMarks$);
    set(reloadChatThreadIndicators$);
    const indicators = await get(chatThreadIndicators$);
    signal.throwIfAborted();
    set(reconcileReadMarks$, marks, indicators.unreadAt);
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
export const startChatThreadIndicatorsRefresh$ = command(
  ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    detach(
      set(get(chatThreadIndicatorsRefreshThrottle$), signal),
      Reason.Daemon,
      "chat thread indicators refresh",
    );
  },
);

export const handleChatThreadReadCursorUpdated$ = command(
  ({ set }, payload: unknown, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (
      typeof payload === "object" &&
      payload !== null &&
      "threadId" in payload &&
      typeof payload.threadId === "string" &&
      "lastReadAt" in payload
    ) {
      if (payload.lastReadAt === null) {
        // Invalidate the previous read before waiting on the shared refresh.
        // Its late receipt must not hide this unread or override a newer read.
        set(clearOptimisticReadMark$, payload.threadId);
      } else if (typeof payload.lastReadAt === "string") {
        const parsed = Date.parse(payload.lastReadAt);
        if (!Number.isNaN(parsed)) {
          set(recordOptimisticReadMark$, payload.threadId, parsed);
        }
      }
    }
    set(startChatThreadIndicatorsRefresh$, signal);
  },
);

export const sidebarActiveThreadIds$ = computed(
  async (get): Promise<ReadonlySet<string>> => {
    const indicators = await get(chatThreadIndicators$);
    return activeIds(indicators.threads);
  },
);
