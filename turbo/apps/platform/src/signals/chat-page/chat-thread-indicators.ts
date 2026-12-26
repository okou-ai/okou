import { chatThreadsContract } from "@okouai/api-contracts/client/chat-threads";
import { sessionTokenExpired } from "../api-client-base.ts";
import { command, computed, state } from "ccstate";

import type { Indicators } from "@okouai/api-contracts/contracts/chat-threads";
import { accept } from "../../lib/accept.ts";
import { apiClient$, appApiClient$ } from "../api-client.ts";
import { clerkResourceVersion$ } from "../auth.ts";

import { rootVersion$ } from "../root-signal.ts";
import { detach, Reason, throttleCommand } from "../utils.ts";
import {
  clearOptimisticReadMark$,
  optimisticReadMarks$,
  recordOptimisticReadMark$,
  reconcileReadMarks$,
} from "./optimistic-chat-thread-read-marks.ts";

const CHAT_THREAD_INDICATORS_RELOAD_THROTTLE_MS = 1000;

const initialIndicators$ = computed(async (get) => {
  get(rootVersion$);
  const result = await accept(
    get(appApiClient$)(chatThreadsContract).indicators(),
    [200],
    undefined,
    {
      onUnauthorized(response) {
        if (sessionTokenExpired(response)) {
          get(clerkResourceVersion$);
        }
      },
    },
  );
  return result.body;
});
const refreshedIndicators$ = state<Indicators | null>(null);

export const setupChatThreadIndicators$ = command(({ set }) => {
  set(refreshedIndicators$, null);
});

// The initial read remains lazy. A failed background request is an error for
// its caller, but cannot establish that any running chat has finished.
export const chatThreadIndicators$ = computed(async (get) => {
  return get(refreshedIndicators$) ?? (await get(initialIndicators$));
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
    const { body } = await accept(
      get(apiClient$)(chatThreadsContract).indicators({
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    set(refreshedIndicators$, body);
    set(reconcileReadMarks$, marks, body.unreadAt);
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
