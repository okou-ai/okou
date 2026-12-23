import { command, computed, state } from "ccstate";
import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";

import type { Indicators } from "@okouai/api-contracts/contracts/chat-threads";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { readEndedWithExpiredSession } from "../api-client-base.ts";
import { clerkResourceVersion$ } from "../auth.ts";
import { rootSignal$, rootVersion$ } from "../root-signal.ts";
import { detach, Reason, throttleCommand } from "../utils.ts";
import {
  clearOptimisticReadMark$,
  optimisticReadMarks$,
  recordOptimisticReadMark$,
  reconcileReadMarks$,
} from "./optimistic-chat-thread-read-marks.ts";

const CHAT_THREAD_INDICATORS_RELOAD_THROTTLE_MS = 1000;

const chatThreadIndicatorsReload$ = state(0);

/** Async computed — reads chat thread indicators from the API. */
export const chatThreadIndicators$ = computed(async (get) => {
  get(chatThreadIndicatorsReload$);
  const client = get(apiClient$)(chatThreadsContract);
  const request = client.indicators();
  if (await readEndedWithExpiredSession(request)) {
    get(clerkResourceVersion$);
  }
  const result = await accept(request, [200]);
  return result.body;
});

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
export const startChatThreadIndicatorsRefresh$ = command(({ get, set }) => {
  const signal = get(rootSignal$);
  detach(
    set(get(chatThreadIndicatorsRefreshThrottle$), signal),
    Reason.Daemon,
    "chat thread indicators refresh",
  );
});

export const handleChatThreadReadCursorUpdated$ = command(
  ({ set }, payload: unknown) => {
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
    set(startChatThreadIndicatorsRefresh$);
  },
);

export const sidebarActiveThreadIds$ = computed(
  async (get): Promise<ReadonlySet<string>> => {
    const indicators = await get(chatThreadIndicators$);
    return activeIds(indicators.threads);
  },
);
